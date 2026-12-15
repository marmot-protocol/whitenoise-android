package dev.ipf.whitenoise.android.amber

import android.util.Log
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.core.nostr.NostrEventVerifier
import dev.ipf.whitenoise.android.core.nostr.toHex
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val AMBER_RECONNECT_CHALLENGE_KIND = 450
private const val AMBER_RECONNECT_CHALLENGE_TAG = "challenge"
private const val AMBER_RECONNECT_CHALLENGE_NONCE_BYTES = 32
private const val AMBER_RECONNECT_CHALLENGE_CONTENT = "White Noise signer reconnect proof"
private const val MILLIS_PER_SECOND = 1000L

/**
 * Fresh unsigned NIP-01 challenge event used to prove private-key possession over a fresh nonce
 * before persisting an unpinned Amber signer package and certificate pin during setup reconnect (#5126).
 */
internal data class AmberReconnectChallenge(
    val pubkeyHex: String,
    val createdAt: Long,
    val nonceHex: String,
) {
    val normalizedPubkeyHex: String = pubkeyHex.lowercase(Locale.ROOT)
    val expectedTags: List<List<String>> = listOf(listOf(AMBER_RECONNECT_CHALLENGE_TAG, nonceHex))

    fun toUnsignedEventJson(): String =
        JSONObject()
            .put("pubkey", normalizedPubkeyHex)
            .put("created_at", createdAt)
            .put("kind", AMBER_RECONNECT_CHALLENGE_KIND)
            .put("tags", JSONArray().put(JSONArray().put(AMBER_RECONNECT_CHALLENGE_TAG).put(nonceHex)))
            .put("content", AMBER_RECONNECT_CHALLENGE_CONTENT)
            .toString()

    /**
     * Parses [signedEventJson], ensures the signed event matches every challenge field (pubkey, kind,
     * created_at, content, and fresh nonce tag), and verifies its canonical event ID and signature.
     */
    fun verifySignedEvent(
        signedEventJson: String,
        verifySignature: (NostrEvent) -> Boolean = NostrEventVerifier::verifies,
    ): Boolean {
        val parsed = runCatching { NostrEvent.fromJson(JSONObject(signedEventJson)) }.getOrNull() ?: return false
        val matchesChallenge =
            parsed.pubkey == normalizedPubkeyHex &&
                parsed.kind == AMBER_RECONNECT_CHALLENGE_KIND &&
                parsed.createdAt == createdAt &&
                parsed.content == AMBER_RECONNECT_CHALLENGE_CONTENT &&
                parsed.tags == expectedTags
        return matchesChallenge && verifySignature(parsed)
    }

    companion object {
        private val secureRandom = SecureRandom()

        fun create(
            pubkeyHex: String,
            nowSeconds: Long = System.currentTimeMillis() / MILLIS_PER_SECOND,
        ): AmberReconnectChallenge {
            val nonce = ByteArray(AMBER_RECONNECT_CHALLENGE_NONCE_BYTES).also(secureRandom::nextBytes).toHex()
            return AmberReconnectChallenge(
                pubkeyHex = pubkeyHex.lowercase(Locale.ROOT),
                createdAt = nowSeconds,
                nonceHex = nonce,
            )
        }
    }
}

/** Privacy-safe grouped signer state; deliberately carries no account, request, event, or package data. */
internal enum class AmberGroupedSessionState {
    BOOTSTRAP,
    WAITING_FOR_MERGE,
    MERGE_READY,
    ADMISSION_WAIT,
}

/** Coarse signer terminal category without signer-controlled result data. */
internal enum class AmberApprovalTerminal {
    PENDING,
    COMPLETED,
    REJECTED,
    UNAVAILABLE,
    TIMED_OUT,
}

internal data class AmberApprovalDiagnostic(
    val operationType: String,
    val sessionState: AmberGroupedSessionState,
    val launchCount: Int,
    val terminal: AmberApprovalTerminal,
)

/** Emits only bounded categorical Amber approval diagnostics. */
internal object AmberApprovalDiagnostics {
    private const val TAG = "AmberSigner"

    @Volatile
    private var testObserver: ((AmberApprovalDiagnostic) -> Unit)? = null

    fun record(
        operationType: String?,
        sessionState: AmberGroupedSessionState,
        launchCount: Int,
        terminal: AmberApprovalTerminal,
    ) {
        val safeOperation =
            SignerOp.entries
                .firstOrNull { it.intentType == operationType }
                ?.intentType
                ?: "unknown"
        val diagnostic =
            AmberApprovalDiagnostic(
                operationType = safeOperation,
                sessionState = sessionState,
                launchCount = launchCount.coerceAtLeast(0),
                terminal = terminal,
            )
        Log.d(
            TAG,
            "operation=${diagnostic.operationType} grouped_session=${diagnostic.sessionState.name.lowercase()} " +
                "launch_count=${diagnostic.launchCount} terminal=${diagnostic.terminal.name.lowercase()}",
        )
        testObserver?.invoke(diagnostic)
    }

    internal fun observeForTest(observer: ((AmberApprovalDiagnostic) -> Unit)?) {
        testObserver = observer
    }

    internal fun resetForTest() {
        testObserver = null
    }
}

private const val GROUPED_SCREEN_WINDOW_MS = 30_000L
private const val MAX_TRACKED_GROUP_KEYS = 64

internal data class AmberGroupKey(
    val signerPackage: String,
    val currentUser: String,
    // Login has no current_user yet. Its request id makes direct login
    // exclusive instead of letting two account creations share one group.
    val loginRequestId: String?,
)

internal class AmberApprovalDeadline(
    timeoutMs: Long,
) {
    private val expiresAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))

    fun remainingNanos(): Long = (expiresAtNanos - System.nanoTime()).coerceAtLeast(0)

    fun isExpired(): Boolean = remainingNanos() == 0L

    fun tryAcquire(semaphore: Semaphore): Boolean =
        try {
            semaphore.tryAcquire(remainingNanos(), TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
}

internal enum class AmberGroupedAdmission {
    ADMITTED,
    BUSY_TIMED_OUT,
    RATE_BUDGET_TIMED_OUT,
}

/** Fair admission gate: one serialized prompt or one same-account group. */
internal class AmberApprovalModeGate {
    private val lock = ReentrantLock(true)
    private val changed = lock.newCondition()
    private var serializedActive = false
    private var serializedWaiters = 0
    private var groupedKey: AmberGroupKey? = null
    private var groupedCallers = 0
    private val groupedScreenStarts = linkedMapOf<AmberGroupKey, ArrayDeque<Long>>()

    fun enterSerialized(deadline: AmberApprovalDeadline): Boolean =
        lock.withLock {
            serializedWaiters += 1
            try {
                while (serializedActive || groupedCallers > 0) {
                    if (!changed.awaitUntil(deadline)) return false
                }
                serializedActive = true
                true
            } finally {
                serializedWaiters -= 1
                changed.signalAll()
            }
        }

    fun leaveSerialized() {
        lock.withLock {
            serializedActive = false
            changed.signalAll()
        }
    }

    fun enterGrouped(
        key: AmberGroupKey,
        deadline: AmberApprovalDeadline,
    ): AmberGroupedAdmission =
        lock.withLock {
            var admitted = false
            while (!admitted) {
                while (cannotEnterGrouped(key)) {
                    if (!changed.awaitUntil(deadline)) return@withLock AmberGroupedAdmission.BUSY_TIMED_OUT
                }
                if (groupedCallers > 0 && groupedKey == key) {
                    groupedCallers += 1
                    admitted = true
                } else if (groupedScreenBudgetWaitNanos(key) == 0L) {
                    groupedKey = key
                    groupedCallers = 1
                    admitted = true
                } else {
                    val budgetWaitNanos = groupedScreenBudgetWaitNanos(key)
                    if (!changed.awaitFor(deadline, budgetWaitNanos)) {
                        return@withLock AmberGroupedAdmission.RATE_BUDGET_TIMED_OUT
                    }
                }
            }
            AmberGroupedAdmission.ADMITTED
        }

    private fun cannotEnterGrouped(key: AmberGroupKey): Boolean =
        serializedActive ||
            serializedWaiters > 0 ||
            groupedKey?.let { it != key } == true

    fun leaveGrouped() {
        lock.withLock {
            groupedCallers -= 1
            if (groupedCallers == 0) groupedKey = null
            changed.signalAll()
        }
    }

    private fun groupedScreenBudgetWaitNanos(key: AmberGroupKey): Long {
        val now = System.nanoTime()
        purgeExpiredScreenStarts(now)
        val starts = groupedScreenStarts[key]
        val windowNanos = TimeUnit.MILLISECONDS.toNanos(GROUPED_SCREEN_WINDOW_MS)
        return when {
            starts == null && groupedScreenStarts.size < MAX_TRACKED_GROUP_KEYS -> 0L
            starts == null -> {
                val oldestTrackedStart = groupedScreenStarts.values.minOf { it.first() }
                (oldestTrackedStart + windowNanos - now).coerceAtLeast(1L)
            }
            starts.size < AmberActivityCoordinator.MAX_GROUPED_SCREEN_STARTS -> 0L
            else -> (starts.first() + windowNanos - now).coerceAtLeast(1L)
        }
    }

    fun recordGroupedScreenStart(key: AmberGroupKey) {
        lock.withLock {
            val now = System.nanoTime()
            purgeExpiredScreenStarts(now)
            check(key in groupedScreenStarts || groupedScreenStarts.size < MAX_TRACKED_GROUP_KEYS)
            groupedScreenStarts.getOrPut(key) { ArrayDeque() }.addLast(now)
            changed.signalAll()
        }
    }

    private fun purgeExpiredScreenStarts(now: Long) {
        val windowNanos = TimeUnit.MILLISECONDS.toNanos(GROUPED_SCREEN_WINDOW_MS)
        val iterator = groupedScreenStarts.iterator()
        while (iterator.hasNext()) {
            val starts = iterator.next().value
            while (starts.isNotEmpty() && now - starts.first() >= windowNanos) starts.removeFirst()
            if (starts.isEmpty()) iterator.remove()
        }
    }

    fun resetForTest() {
        lock.withLock {
            serializedActive = false
            serializedWaiters = 0
            groupedKey = null
            groupedCallers = 0
            groupedScreenStarts.clear()
            changed.signalAll()
        }
    }

    private fun Condition.awaitUntil(deadline: AmberApprovalDeadline): Boolean {
        val remaining = deadline.remainingNanos()
        if (remaining <= 0) return false
        return try {
            awaitNanos(remaining) > 0
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun Condition.awaitFor(
        deadline: AmberApprovalDeadline,
        requestedNanos: Long,
    ): Boolean {
        val remaining = deadline.remainingNanos()
        if (remaining <= 0) return false
        return try {
            awaitNanos(minOf(remaining, requestedNanos))
            !deadline.isExpired()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
