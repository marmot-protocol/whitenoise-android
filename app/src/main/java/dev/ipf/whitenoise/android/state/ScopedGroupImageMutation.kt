package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import android.net.DnsResolver
import android.net.InetAddresses
import android.os.CancellationSignal
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** An image mutation whose editor may stop owning its failure while native work is suspended. */
internal class ScopedGroupImageMutation<out T>(
    val value: T,
    val isActive: () -> Boolean,
) {
    var viewerPermissionCheck: Boolean = false
        private set
    var reconcilePrimary: Boolean = false
        private set

    /** False once a viewer attempt has lost its owner; editor attempts keep committing after their screen closes. */
    fun stillOwned(): Boolean = !viewerPermissionCheck || isActive()

    /** Opts this single viewer attempt into authoritative admission and committed-image reconciliation. */
    fun forViewer(reconcile: Boolean): ScopedGroupImageMutation<T> {
        viewerPermissionCheck = true
        reconcilePrimary = reconcile
        return this
    }
}

/**
 * Short-lived, privacy-safe timing for one create/open attempt (#1729).
 * Logs stage names and elapsed durations only — never names, identities, or ids.
 */
internal class ChatCreateOpenTiming private constructor() {
    private val startedAtNanos = System.nanoTime()
    private var lastMarkNanos = startedAtNanos

    fun mark(stage: String) {
        val now = System.nanoTime()
        val elapsedMs = (now - startedAtNanos) / NANOS_PER_MS
        val deltaMs = (now - lastMarkNanos) / NANOS_PER_MS
        lastMarkNanos = now
        Log.d(TAG, "stage=$stage elapsed_ms=$elapsedMs delta_ms=$deltaMs")
    }

    companion object {
        private const val TAG = "ChatCreateOpen"
        private const val NANOS_PER_MS = 1_000_000L

        const val STAGE_CONFIRM_TAP = "confirm_tap"
        const val STAGE_IDENTIFIER_INPUT = "identifier_input"
        const val STAGE_IDENTIFIER_RESOLVED = "identifier_resolved"
        const val STAGE_IDENTIFIER_INVALID = "identifier_invalid"
        const val STAGE_RECIPIENT_REPLACED = "recipient_replaced"
        const val STAGE_RECIPIENT_ROW_READY = "recipient_row_ready"
        const val STAGE_PROFILE_REFRESH_START = "profile_refresh_start"
        const val STAGE_PROFILE_REFRESH_RETURN = "profile_refresh_return"
        const val STAGE_PROFILE_DISPLAYED = "profile_displayed"
        const val STAGE_KEY_PACKAGE_PREWARM_START = "key_package_prewarm_start"
        const val STAGE_KEY_PACKAGE_PREWARM_RETURN = "key_package_prewarm_return"
        const val STAGE_KEY_PACKAGE_PREWARM_FAILED = "key_package_prewarm_failed"
        const val STAGE_EXISTING_DM_LOOKUP_START = "existing_dm_lookup_start"
        const val STAGE_EXISTING_DM_LOOKUP_RETURN = "existing_dm_lookup_return"
        const val STAGE_EXISTING_DM_LOOKUP_FAILED = "existing_dm_lookup_failed"
        const val STAGE_MDK_CREATE_START = "mdk_create_start"
        const val STAGE_MDK_CREATE_RETURN = "mdk_create_return"
        const val STAGE_AUTHORITATIVE_READ_START = "authoritative_read_start"
        const val STAGE_AUTHORITATIVE_READ_RETURN = "authoritative_read_return"
        const val STAGE_CONVERSATION_FRAME_READY = "conversation_frame_ready"
        const val STAGE_COMPOSER_READY = "composer_ready"
        const val STAGE_CREATE_FAILED = "create_failed"
        const val STAGE_AUTHORITATIVE_READ_FAILED = "authoritative_read_failed"
        const val STAGE_CANCELLED = "create_cancelled"

        fun begin(): ChatCreateOpenTiming = ChatCreateOpenTiming()
    }
}

/** Owns one end-to-end recipient/create/open trace without adding more state to AppState. */
internal class ChatCreateOpenTimingTracker {
    private var timing: ChatCreateOpenTiming? = null

    fun begin(
        stage: String,
        restart: Boolean,
    ) {
        if (restart || timing == null) timing = ChatCreateOpenTiming.begin()
        timing?.mark(stage)
    }

    fun mark(stage: String) = timing?.mark(stage)

    fun isActive(): Boolean = timing != null

    fun finish(stage: String) {
        mark(stage)
        timing = null
    }
}

private const val COMPOSER_TOOLBAR_KEY = "composer_toolbar_v1"

/** The AppState-owned host preference is shared across accounts, unlike per-draft expansion geometry. */
internal class ComposerToolbarPreference(
    private val preferences: SharedPreferences,
    private val scope: CoroutineScope,
    private val commitMutex: Mutex,
) {
    var value by mutableStateOf(read())
        private set
    var saving by mutableStateOf(false)
        private set

    /** Latest local intent is retained across editor dismissal, including a retryable failure. */
    var requestedValue by mutableStateOf(value)
        private set
    var failed by mutableStateOf(false)
        private set
    private var latestRequest = 0
    private var pendingSaves = 0

    private fun read(): ComposerToolbarSettings =
        ComposerToolbarSettings.decode(
            runCatching {
                preferences.getString(COMPOSER_TOOLBAR_KEY, null)
            }.getOrNull(),
        )

    /** Serialize every completed edit, including rapid changes, and publish only successful disk writes. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun save(
        settings: ComposerToolbarSettings,
        onComplete: (Boolean) -> Unit,
    ) {
        val next = settings.normalized()
        val request = ++latestRequest
        requestedValue = next
        failed = false
        if (!saving && next == value) {
            onComplete(true)
            return
        }
        pendingSaves++
        saving = true
        scope.launch(start = CoroutineStart.ATOMIC) {
            var completed = false
            try {
                commitMutex.withLock {
                    val previous = value
                    val committed = commit(next, previous)
                    withContext(NonCancellable) {
                        if (committed) value = next
                        if (request == latestRequest) failed = !committed
                        completed = true
                        onComplete(committed)
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (!completed) {
                        if (request == latestRequest) failed = true
                        onComplete(false)
                    }
                    pendingSaves--
                    saving = pendingSaves > 0
                }
            }
        }
    }

    /** SharedPreferences mutates memory before returning a disk failure; restore the last confirmed value. */
    private suspend fun commit(
        next: ComposerToolbarSettings,
        previous: ComposerToolbarSettings,
    ): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            val success =
                runCatching {
                    preferences.edit().putString(COMPOSER_TOOLBAR_KEY, next.encode()).commit()
                }.getOrDefault(false)
            if (success && ComposerShortcut.Agent !in next.displayedShortcuts) {
                AgentMessageTargetPreferences.clearAll(preferences)
            }
            if (!success) {
                runCatching {
                    preferences.edit().putString(COMPOSER_TOOLBAR_KEY, previous.encode()).commit()
                }
            }
            success
        }
}

/** Starts an asynchronous platform query; the cancellation signal owns its complete lifetime. */
internal typealias KeyPackageDeletionDnsQuery =
    (String, Int, CancellationSignal, DnsResolver.Callback<List<InetAddress>>) -> Unit

/**
 * Resolves deletion sources without blocking an IO worker in getAllByName.
 * Numeric literals use Android's strict non-DNS parser; malformed IPv6 cannot become a hostname query.
 * The caller owns the per-host and total deadlines, which cancel the actual platform query here.
 */
internal suspend fun resolveKeyPackageDeletionHost(
    host: String,
    query: KeyPackageDeletionDnsQuery = ::startKeyPackageDeletionDnsQuery,
): Array<InetAddress>? =
    when {
        InetAddresses.isNumericAddress(host) -> arrayOf(InetAddresses.parseNumericAddress(host))
        ':' in host -> null
        else -> resolveKeyPackageDeletionAddressFamilies(host, query)
    }

/**
 * Queries both families without the platform overload's unrelated direct-route probes.
 * Every family must finish successfully, including empty NODATA replies, before any address is trusted.
 * A failed family cancels its sibling; the caller's single deadline cancels both outstanding queries.
 */
private suspend fun resolveKeyPackageDeletionAddressFamilies(
    host: String,
    query: KeyPackageDeletionDnsQuery,
): Array<InetAddress>? =
    try {
        coroutineScope {
            listOf(DnsResolver.TYPE_A, DnsResolver.TYPE_AAAA)
                .map { type ->
                    async {
                        awaitKeyPackageDeletionDnsAnswer(host, type, query) ?: throw DnsFamilyUnavailable()
                    }
                }.awaitAll()
                .flatMap { it.toList() }
                .distinct()
                .takeIf { it.isNotEmpty() }
                ?.toTypedArray()
        }
    } catch (_: DnsFamilyUnavailable) {
        null
    }

/** Bridges answer/error/cancellation races without accepting duplicate or late callbacks. */
private suspend fun awaitKeyPackageDeletionDnsAnswer(
    host: String,
    type: Int,
    query: KeyPackageDeletionDnsQuery,
): Array<InetAddress>? =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        val completed = AtomicBoolean(false)
        continuation.invokeOnCancellation {
            completed.set(true)
            signal.cancel()
        }

        fun finish(answer: Array<InetAddress>?) {
            if (completed.compareAndSet(false, true)) continuation.resume(answer)
        }

        val callback =
            object : DnsResolver.Callback<List<InetAddress>> {
                /** Only successful DNS replies can contribute public-address candidates. */
                override fun onAnswer(
                    answer: List<InetAddress>,
                    rcode: Int,
                ) {
                    finish(answer.takeIf { rcode == 0 }?.toTypedArray())
                }

                /** Platform resolution errors remain recoverable without revealing the hostname. */
                override fun onError(error: DnsResolver.DnsException) {
                    finish(null)
                }
            }
        try {
            if (continuation.isActive) query(host, type, signal, callback)
        } catch (failure: CancellationException) {
            continuation.cancel(failure)
        } catch (_: Exception) {
            signal.cancel()
            finish(null)
        }
    }

/** Uses the requested DNS record type on the default DNS network, without route-capability guessing. */
private fun startKeyPackageDeletionDnsQuery(
    host: String,
    type: Int,
    signal: CancellationSignal,
    callback: DnsResolver.Callback<List<InetAddress>>,
) {
    DnsResolver.getInstance().query(null, host, type, DnsResolver.FLAG_EMPTY, DNS_CALLBACK_EXECUTOR, signal, callback)
}

/** Internal failure marker cancels sibling queries without exposing a hostname or platform error. */
private class DnsFamilyUnavailable : Exception()

private val DNS_CALLBACK_EXECUTOR = Executor { task -> task.run() }
