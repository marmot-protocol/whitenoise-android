package dev.ipf.whitenoise.android.ui.conversation.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal const val MAX_WORKERS_PER_AUTHORITY = 4

/** Per-slot worker token whose flags are mutated only under [ProviderWorkerBudget]'s lock. */
internal class WorkerPermit internal constructor(
    val authority: String?,
) {
    internal var abandoned: Boolean = false
    internal var released: Boolean = false
}

/**
 * Atomic per-authority worker quota tracking active vs genuinely abandoned (wedged) workers via per-slot
 * [WorkerPermit] tokens.
 *
 * Healthy concurrent reads on the same Android authority wait cleanly for a slot within their timeout instead of
 * failing fast on millisecond 0. Only when [MAX_WORKERS_PER_AUTHORITY] workers are genuinely abandoned (wedged past
 * timeout/cancel) on that authority do callers fail fast with [ProviderReadResult.Saturated], preserving global
 * threads for healthy authorities. Because [markAbandoned] and [release] mutate the same [WorkerPermit] under one
 * lock, no interleaving can leak an abandoned count.
 */
internal object ProviderWorkerBudget {
    private val lock = Any()
    private val states = HashMap<String, AuthorityBudget>()

    /**
     * Acquires one [WorkerPermit] for [authority], waiting up to [timeoutMs] when healthy reads momentarily fill
     * the authority's slots, or returning null immediately if [MAX_WORKERS_PER_AUTHORITY] workers are wedged.
     */
    @Suppress("ReturnCount") // Null/blank, fast-acquire/fail-fast, and queued wait are distinct exit paths.
    suspend fun acquire(
        authority: String?,
        timeoutMs: Long,
        scheduler: ScheduledExecutorService,
    ): WorkerPermit? {
        if (authority.isNullOrBlank()) return WorkerPermit(null)
        val waiter: CompletableDeferred<WorkerPermit?>
        synchronized(lock) {
            val state = states.getOrPut(authority) { AuthorityBudget() }
            if (state.abandoned >= MAX_WORKERS_PER_AUTHORITY) {
                pruneIfIdleLocked(authority, state)
                return null
            }
            if (state.active < MAX_WORKERS_PER_AUTHORITY) {
                state.active += 1
                return WorkerPermit(authority)
            }
            waiter = CompletableDeferred()
            state.waiters.addLast(waiter)
        }
        return awaitSlot(authority, waiter, timeoutMs, scheduler)
    }

    /** Marks [permit] abandoned if not yet released, failing queued waiters immediately if the authority is wedged. */
    fun markAbandoned(permit: WorkerPermit) {
        val authority = permit.authority
        if (authority.isNullOrBlank()) return
        val failedWaiters = mutableListOf<CompletableDeferred<WorkerPermit?>>()
        synchronized(lock) {
            if (permit.released || permit.abandoned) return
            permit.abandoned = true
            val state = states[authority] ?: return
            state.abandoned += 1
            if (state.abandoned >= MAX_WORKERS_PER_AUTHORITY) {
                while (state.waiters.isNotEmpty()) {
                    failedWaiters += state.waiters.removeFirst()
                }
            }
        }
        failedWaiters.forEach { it.complete(null) }
    }

    /** Releases [permit] once its worker exits (or submission fails), transferring capacity to queued waiters. */
    fun release(permit: WorkerPermit) {
        val authority = permit.authority
        if (authority.isNullOrBlank()) return
        synchronized(lock) {
            if (permit.released) return
            permit.released = true
            val state = states[authority] ?: return
            state.active = (state.active - 1).coerceAtLeast(0)
            if (permit.abandoned) state.abandoned = (state.abandoned - 1).coerceAtLeast(0)
            grantWaitersLocked(authority, state)
            pruneIfIdleLocked(authority, state)
        }
    }

    /** Suspends until [waiter] receives a [WorkerPermit], times out after [timeoutMs], or the caller cancels. */
    private suspend fun awaitSlot(
        authority: String,
        waiter: CompletableDeferred<WorkerPermit?>,
        timeoutMs: Long,
        scheduler: ScheduledExecutorService,
    ): WorkerPermit? {
        val timer =
            scheduler.schedule(
                { cancelWaiter(authority, waiter) },
                timeoutMs.coerceAtLeast(1L),
                TimeUnit.MILLISECONDS,
            )
        var granted: WorkerPermit? = null
        try {
            val permit = waiter.await()
            if (permit != null && currentCoroutineContext().isActive) {
                granted = permit
            }
        } finally {
            timer.cancel(false)
            if (granted == null) {
                cancelWaiter(authority, waiter)
                if (waiter.isCompleted && !waiter.isCancelled) {
                    waiter.getCompleted()?.let(::release)
                }
            }
        }
        return granted
    }

    /** Removes a timed-out or cancelled waiter and prunes idle authority state. */
    private fun cancelWaiter(
        authority: String,
        waiter: CompletableDeferred<WorkerPermit?>,
    ) {
        synchronized(lock) {
            val state = states[authority] ?: return
            state.waiters.remove(waiter)
            waiter.complete(null)
            pruneIfIdleLocked(authority, state)
        }
    }

    /** Transfers freed worker slots to live waiters when this authority is below both active and abandoned caps. */
    private fun grantWaitersLocked(
        authority: String,
        state: AuthorityBudget,
    ) {
        while (
            state.active < MAX_WORKERS_PER_AUTHORITY &&
            state.abandoned < MAX_WORKERS_PER_AUTHORITY &&
            state.waiters.isNotEmpty()
        ) {
            val next = state.waiters.removeFirst()
            val permit = WorkerPermit(authority)
            if (next.complete(permit)) {
                state.active += 1
            }
        }
    }

    /** Removes [authority] from [states] only once no active, abandoned, or waiting callers remain. */
    private fun pruneIfIdleLocked(
        authority: String,
        state: AuthorityBudget,
    ) {
        if (state.active == 0 && state.abandoned == 0 && state.waiters.isEmpty()) {
            states.remove(authority)
        }
    }

    private class AuthorityBudget {
        var active: Int = 0
        var abandoned: Int = 0
        val waiters = ArrayDeque<CompletableDeferred<WorkerPermit?>>()
    }
}
