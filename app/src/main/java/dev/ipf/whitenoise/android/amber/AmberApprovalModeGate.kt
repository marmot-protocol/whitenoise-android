package dev.ipf.whitenoise.android.amber

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
