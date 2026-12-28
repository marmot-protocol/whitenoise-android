package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val NOTIFICATION_FOREGROUND_MAINTENANCE_MAX_DEFER_MS = 1_500L

/**
 * Coordinates transient, process-owned priority for an active notification tap (#5229):
 *
 * 1. Defers non-critical foreground maintenance (`catchUpAfterForegroundActivation`, avatar refill,
 *    thumbnail reconciliation, delivery mode reconciliation, permission/update polls) until the
 *    opened conversation commits its first frame (or [maxDeferMs] elapses), eliminating main-thread
 *    Binder IPC and FFI contention during tap-to-open.
 * 2. Carries a strictly one-shot cold-start [NotificationTarget] hint from Activity creation into
 *    `bootstrapLocked` so cold launches activate the target account directly with target-first
 *    preloading instead of activating the previous account's full chat list first.
 *
 * Never stores protocol data or caches messages/chats across sessions.
 */
internal class NotificationOpenPriorityCoordinator(
    private val maxDeferMs: Long = NOTIFICATION_FOREGROUND_MAINTENANCE_MAX_DEFER_MS,
) {
    private val lock = Any()
    private var activeRequestId: Long? = null
    private var activeGate: CompletableDeferred<Unit>? = null
    private var pendingMaintenanceJob: Job? = null
    private var foregroundCatchUpCount = 0
    private var foregroundCatchUpGate: CompletableDeferred<Unit>? = null

    @Volatile
    private var coldStartTarget: NotificationTarget? = null

    /** Arms priority for [requestId] and optionally stages [target] as a one-shot cold-start hint. */
    fun beginRoute(
        requestId: Long,
        target: NotificationTarget,
        stageColdStart: Boolean,
    ) {
        if (stageColdStart) coldStartTarget = target
        val replaced =
            synchronized(lock) {
                val previous = activeGate
                activeRequestId = requestId
                activeGate = CompletableDeferred()
                previous
            }
        replaced?.complete(Unit)
    }

    /** Releases priority once [requestId] settles (or unconditionally when [requestId] is null). */
    fun releaseRoute(requestId: Long? = null) {
        val toRelease =
            synchronized(lock) {
                if (requestId != null && activeRequestId != requestId) return
                val current = activeGate
                activeRequestId = null
                activeGate = null
                current
            }
        toRelease?.complete(Unit)
    }

    /** Cancels pending deferred foreground maintenance and releases any held gate on backgrounding. */
    fun onBackgrounded() {
        val (job, gate) =
            synchronized(lock) {
                val j = pendingMaintenanceJob
                pendingMaintenanceJob = null
                val g = activeGate
                activeRequestId = null
                activeGate = null
                j to g
            }
        job?.cancel()
        gate?.complete(Unit)
    }

    /**
     * A newer route superseded the tapped notification: drop its cold-start hint and, when the shell had not yet
     * acknowledged the tap, release [pendingRequestId]'s gate so deferred maintenance does not wait out [maxDeferMs]
     * for a first frame that will never commit. An acknowledged tap keeps its gate while its conversation loads.
     */
    fun supersedeTap(pendingRequestId: Long?) {
        coldStartTarget = null
        if (pendingRequestId != null) releaseRoute(pendingRequestId)
    }

    /** Consumes the one-shot cold-start notification target hint, if any. */
    fun consumeColdStartTarget(): NotificationTarget? {
        val target = coldStartTarget
        coldStartTarget = null
        return target
    }

    /** Returns the staged cold-start message target when eligible to direct startup, without consuming it. */
    fun peekEligibleColdStartMessageTarget(
        appLockRequired: Boolean,
        appLockScreenVisible: Boolean,
        appLockEvaluationPending: Boolean,
    ): NotificationTarget? =
        eligibleColdStartMessageTarget(
            target = coldStartTarget,
            appLockRequired = appLockRequired,
            appLockScreenVisible = appLockScreenVisible,
            appLockEvaluationPending = appLockEvaluationPending,
        )

    /** True when a staged cold-start target may safely skip speculative previous-account prefetch. */
    fun hasEligibleColdStartMessageTarget(
        appLockRequired: Boolean,
        appLockScreenVisible: Boolean,
        appLockEvaluationPending: Boolean,
    ): Boolean =
        peekEligibleColdStartMessageTarget(
            appLockRequired = appLockRequired,
            appLockScreenVisible = appLockScreenVisible,
            appLockEvaluationPending = appLockEvaluationPending,
        ) != null

    /**
     * Runs [maintenance] immediately when no notification tap owns the foreground, or defers it on
     * [scope] until the active notification route commits its first frame (capped at [maxDeferMs]).
     */
    fun runOrDeferForegroundMaintenance(
        scope: CoroutineScope,
        isForeground: () -> Boolean,
        maintenance: () -> Unit,
    ) {
        val gate = synchronized(lock) { activeGate }
        if (gate == null) {
            maintenance()
            return
        }
        val previous =
            synchronized(lock) {
                val prior = pendingMaintenanceJob
                pendingMaintenanceJob =
                    scope.launch {
                        awaitNotificationRoute(gate, maxDeferMs) { synchronized(lock) { activeGate } }
                        if (isForeground()) maintenance()
                    }
                prior
            }
        previous?.cancel()
    }

    /** Tracks active catch-up on its existing scope so speculative reads yield until catch-up settles. */
    fun launchForegroundCatchUp(
        scope: CoroutineScope,
        catchUp: suspend () -> Unit,
    ) {
        synchronized(lock) {
            if (foregroundCatchUpCount++ == 0) foregroundCatchUpGate = CompletableDeferred()
        }
        scope.launch { catchUp() }.invokeOnCompletion {
            val settled =
                synchronized(lock) {
                    if (--foregroundCatchUpCount == 0) {
                        foregroundCatchUpGate.also { foregroundCatchUpGate = null }
                    } else {
                        null
                    }
                }
            settled?.complete(Unit)
        }
    }

    /** Waits for deferred catch-up admission, active catch-up, and any notification's first frame. */
    suspend fun awaitShortcutWarmupPriority() {
        do {
            synchronized(lock) { pendingMaintenanceJob }?.join()
            synchronized(lock) { foregroundCatchUpGate }?.await()
            awaitNotificationRoute(synchronized(lock) { activeGate }, maxDeferMs) { synchronized(lock) { activeGate } }
        } while (synchronized(lock) { pendingMaintenanceJob?.isActive == true || foregroundCatchUpGate != null })
    }

    /**
     * Returns [target] when it is safe to direct cold-start account activation: a plain message
     * notification while App Lock is disabled/inactive so locked sessions never switch accounts.
     */
    fun eligibleColdStartMessageTarget(
        target: NotificationTarget?,
        appLockRequired: Boolean,
        appLockScreenVisible: Boolean,
        appLockEvaluationPending: Boolean,
    ): NotificationTarget? =
        target?.takeIf {
            it.kind == NotificationTargetKind.MESSAGE &&
                it.shortcutCapability == null &&
                !appLockRequired &&
                !appLockScreenVisible &&
                !appLockEvaluationPending
        }
}

/** Follows newer tap gates under one deadline instead of releasing on a superseded tap. */
private suspend fun awaitNotificationRoute(
    gate: CompletableDeferred<Unit>?,
    maxDeferMs: Long,
    currentGate: () -> CompletableDeferred<Unit>?,
) {
    if (gate == null) return
    withTimeoutOrNull(maxDeferMs) {
        var current: CompletableDeferred<Unit>? = gate
        while (current != null) {
            current.await()
            current = currentGate()
        }
    }
}
