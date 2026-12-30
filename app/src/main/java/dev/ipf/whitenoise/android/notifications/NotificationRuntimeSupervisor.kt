package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class NotificationRuntimeRetryPolicy(
    val maxAttempts: Int = 4,
    val initialDelayMillis: Long = 1_000L,
    val maxDelayMillis: Long = 8_000L,
) {
    init {
        require(maxAttempts > 0)
        require(initialDelayMillis >= 0L)
        require(maxDelayMillis >= initialDelayMillis)
    }
}

internal sealed interface NotificationRuntimeSupervisionOutcome {
    data class Started(
        val attempts: Int,
    ) : NotificationRuntimeSupervisionOutcome

    data class Exhausted(
        val attempts: Int,
        val failureClass: String,
    ) : NotificationRuntimeSupervisionOutcome

    data class RecoveryBoundaryChanged(
        val attempts: Int,
    ) : NotificationRuntimeSupervisionOutcome

    /** Push recovery was deferred or skipped (for example under retry backoff) without starting runtime. */
    data object Deferred : NotificationRuntimeSupervisionOutcome
}

internal enum class NotificationRuntimeBootstrapAction {
    Continue,
    Finish,

    /** Keep the service running and start another round after a longer wait (#6352). */
    RetryLater,
    StopAfterExhaustion,
}

/** Lifecycle diagnostics emitted by [NotificationBootstrapCoordinator]. */
internal enum class NotificationBootstrapDiagnostic {
    RUNTIME_RECOVERED,
    RETRY_BOUNDARY_CHANGED,
    RETRIES_EXHAUSTED,
}

internal data class NotificationRuntimeBootstrapDecision(
    val action: NotificationRuntimeBootstrapAction,
    val completedPushWakeGeneration: Long,
    val pendingUserOwnedStart: Boolean,
    val recordPendingPushWakeCatchUp: Boolean = false,
)

internal data class NotificationRuntimeBootstrapSnapshot(
    val attemptedStartId: Int,
    val latestStartId: Int,
    val attemptedPushWakeGeneration: Long?,
    val pendingPushWakeGeneration: Long,
    val completedPushWakeGeneration: Long,
    val pendingNativePushRegistrationSync: Boolean,
    val pendingUserOwnedStart: Boolean,
    val backgroundConnectionEnabled: Boolean = false,
    val pendingCapabilityFallback: Boolean = false,
)

/** Live service-owned state and callbacks driven by [NotificationBootstrapCoordinator]. */
internal interface NotificationBootstrapHost {
    val latestStartId: Int
    val pendingPushWakeGeneration: Long
    var completedPushWakeGeneration: Long
    var pendingUserOwnedStart: Boolean
    val pendingNativePushRegistrationSync: Boolean
    val capabilityFallbackRequests: CapabilityFallbackServiceRequests

    /** Whether Keep connected may run now: chosen, and Android shows the app's notifications (#6381). */
    suspend fun keepConnectedMayRun(): Boolean

    /** Reads the durable native-push sync flag off-main when a push wake did not run the drain step. */
    suspend fun durablePushSyncPending(): Boolean = false

    suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome

    fun onCapabilityFallbackStarted(generations: Set<Long>)

    fun onCapabilityFallbackUnavailable(generations: Set<Long>)

    /** Reports whether the kept connection is waiting for its next round of attempts. */
    fun onConnectionStalled(stalled: Boolean)

    /** Suspends until Android delivers another start command, or the connection comes up without this loop. */
    suspend fun awaitNextStart()

    fun recordPendingPushWakeCatchUp()

    fun releaseConnection(startId: Int)

    fun onDiagnostic(
        event: NotificationBootstrapDiagnostic,
        attempts: Int,
    )
}

/**
 * Runs the foreground-service bootstrap loop across push-wake and non-push rounds until a
 * terminal decision settles, then releases one-shot connections when Keep connected may not run.
 *
 * While Keep connected may run, a failed round never ends the service, because Android may refuse to
 * start it again from the background. The next round follows after [slowRetryDelays], or at once
 * when another start arrives or the connection recovers by itself (#6352).
 */
internal class NotificationBootstrapCoordinator(
    private val host: NotificationBootstrapHost,
    private val slowRetryDelays: Iterator<Long> = connectionSlowRetryDelays().iterator(),
) {
    // The last round's answer: a second read after the decision would let a new start slip past the loop (#6381).
    private var keepConnected = false

    /** Drives rounds from [initialTrigger] until completion, boundary change, or terminal failure. */
    suspend fun run(
        initialTrigger: ForegroundStartTrigger,
        bootstrapStartId: Int,
        stopWhenFinished: Boolean,
    ): NotificationRuntimeBootstrapAction {
        var action = NotificationRuntimeBootstrapAction.Continue
        var terminalStartId = bootstrapStartId
        while (action == NotificationRuntimeBootstrapAction.Continue ||
            action == NotificationRuntimeBootstrapAction.RetryLater
        ) {
            if (action == NotificationRuntimeBootstrapAction.RetryLater) {
                withTimeoutOrNull(slowRetryDelays.next()) { host.awaitNextStart() }
            }
            val attemptStartId = host.latestStartId
            terminalStartId = attemptStartId
            val pushWakeGeneration = host.pendingPushWakeGeneration
            val pushWakePending = pushWakeGeneration > host.completedPushWakeGeneration
            val attemptTrigger =
                attemptTriggerForBootstrapRound(
                    pushWakePending = pushWakePending,
                    pendingUserOwnedStart = host.pendingUserOwnedStart,
                    initialTrigger = initialTrigger,
                )
            val outcome = host.superviseAttempt(attemptTrigger)
            action =
                applyOutcome(
                    outcome = outcome,
                    attemptedStartId = attemptStartId,
                    attemptedPushWakeGeneration = pushWakeGeneration.takeIf { pushWakePending },
                )
        }
        host.recordPendingPushWakeCatchUp()
        if (action == NotificationRuntimeBootstrapAction.Finish &&
            shouldStopAfterOneShotForegroundStart(stopWhenFinished, keepConnected)
        ) {
            host.releaseConnection(terminalStartId)
        }
        return action
    }

    /** Applies one supervision outcome against live service state and returns the next loop action. */
    private suspend fun applyOutcome(
        outcome: NotificationRuntimeSupervisionOutcome,
        attemptedStartId: Int,
        attemptedPushWakeGeneration: Long?,
    ): NotificationRuntimeBootstrapAction {
        val incomplete =
            outcome is NotificationRuntimeSupervisionOutcome.Deferred ||
                outcome is NotificationRuntimeSupervisionOutcome.Exhausted
        if (incomplete) {
            // Clear cached readiness before any IO suspension so a joining Local cutover cannot
            // receive an immediate acknowledgement while the receiver is unverified or down.
            val invalidated = host.capabilityFallbackRequests.clearRuntimeReady()
            if (invalidated.isNotEmpty()) host.onCapabilityFallbackUnavailable(invalidated)
        }
        val durablePushSync =
            if (incomplete && attemptedPushWakeGeneration != null && !host.pendingNativePushRegistrationSync) {
                host.durablePushSyncPending()
            } else {
                false
            }
        keepConnected = host.keepConnectedMayRun()
        val decision =
            decideNotificationRuntimeBootstrap(
                outcome = outcome,
                snapshot =
                    NotificationRuntimeBootstrapSnapshot(
                        attemptedStartId = attemptedStartId,
                        latestStartId = host.latestStartId,
                        attemptedPushWakeGeneration = attemptedPushWakeGeneration,
                        pendingPushWakeGeneration = host.pendingPushWakeGeneration,
                        completedPushWakeGeneration = host.completedPushWakeGeneration,
                        pendingNativePushRegistrationSync =
                            host.pendingNativePushRegistrationSync || durablePushSync,
                        pendingUserOwnedStart = host.pendingUserOwnedStart,
                        backgroundConnectionEnabled = keepConnected,
                        pendingCapabilityFallback = host.capabilityFallbackRequests.hasPendingRequest,
                    ),
            )
        host.completedPushWakeGeneration = decision.completedPushWakeGeneration
        host.pendingUserOwnedStart = decision.pendingUserOwnedStart
        if (decision.recordPendingPushWakeCatchUp) host.recordPendingPushWakeCatchUp()
        dispatchOutcomeEffects(outcome, decision, attemptedStartId)
        return decision.action
    }

    /** Dispatches capability-fallback, diagnostic, and connection-release side effects for [outcome]. */
    private fun dispatchOutcomeEffects(
        outcome: NotificationRuntimeSupervisionOutcome,
        decision: NotificationRuntimeBootstrapDecision,
        attemptedStartId: Int,
    ) {
        when (outcome) {
            is NotificationRuntimeSupervisionOutcome.Started -> {
                host.onConnectionStalled(false)
                host.onCapabilityFallbackStarted(host.capabilityFallbackRequests.onRuntimeStarted())
                if (outcome.attempts > 1) {
                    host.onDiagnostic(NotificationBootstrapDiagnostic.RUNTIME_RECOVERED, outcome.attempts)
                }
            }
            is NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged -> {
                host.onCapabilityFallbackUnavailable(host.capabilityFallbackRequests.onRuntimeUnavailable())
                host.onDiagnostic(NotificationBootstrapDiagnostic.RETRY_BOUNDARY_CHANGED, outcome.attempts)
            }
            is NotificationRuntimeSupervisionOutcome.Deferred ->
                handleIncompleteOutcome(decision, attemptedStartId, exhaustedAttempts = null)
            is NotificationRuntimeSupervisionOutcome.Exhausted ->
                handleIncompleteOutcome(decision, attemptedStartId, exhaustedAttempts = outcome.attempts)
        }
    }

    /**
     * Retains pending requests on handoff. Otherwise drops them, then keeps a wanted connection for its
     * next round and releases any other.
     */
    private fun handleIncompleteOutcome(
        decision: NotificationRuntimeBootstrapDecision,
        attemptedStartId: Int,
        exhaustedAttempts: Int?,
    ) {
        if (decision.action == NotificationRuntimeBootstrapAction.Continue) return
        host.onCapabilityFallbackUnavailable(host.capabilityFallbackRequests.onRuntimeUnavailable())
        if (exhaustedAttempts != null) {
            host.onDiagnostic(NotificationBootstrapDiagnostic.RETRIES_EXHAUSTED, exhaustedAttempts)
        }
        if (decision.action == NotificationRuntimeBootstrapAction.RetryLater) {
            host.onConnectionStalled(true)
        } else {
            host.releaseConnection(attemptedStartId)
        }
    }
}

/** Waits between rounds of a kept connection: one minute, doubling up to 15 minutes. */
internal fun connectionSlowRetryDelays(): Sequence<Long> =
    generateSequence(CONNECTION_SLOW_RETRY_INITIAL_MS) { (it * 2L).coerceAtMost(CONNECTION_SLOW_RETRY_MAX_MS) }

private const val CONNECTION_SLOW_RETRY_INITIAL_MS = 60_000L
private const val CONNECTION_SLOW_RETRY_MAX_MS = 15 * 60_000L

/** Selects the trigger for one bootstrap round so queued non-push work leaves the 1-attempt push lane. */
internal fun attemptTriggerForBootstrapRound(
    pushWakePending: Boolean,
    pendingUserOwnedStart: Boolean,
    initialTrigger: ForegroundStartTrigger,
): ForegroundStartTrigger =
    when {
        pushWakePending -> ForegroundStartTrigger.PushWake
        pendingUserOwnedStart -> ForegroundStartTrigger.UserToggle
        initialTrigger == ForegroundStartTrigger.PushWake -> ForegroundStartTrigger.SystemWake
        else -> initialTrigger
    }

/**
 * Pure transition for the service-owned bootstrap loop.
 *
 * [attemptedStartId] and [attemptedPushWakeGeneration] fence the work captured
 * before the suspending runtime attempt. A newer start or push wake therefore
 * receives its own bounded round instead of being consumed by an older
 * attempt's terminal result.
 */
internal fun decideNotificationRuntimeBootstrap(
    outcome: NotificationRuntimeSupervisionOutcome,
    snapshot: NotificationRuntimeBootstrapSnapshot,
): NotificationRuntimeBootstrapDecision =
    when (outcome) {
        is NotificationRuntimeSupervisionOutcome.Started -> snapshot.decideStarted()
        is NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged -> snapshot.decideBoundaryChanged()
        is NotificationRuntimeSupervisionOutcome.Deferred,
        is NotificationRuntimeSupervisionOutcome.Exhausted,
        -> snapshot.decideIncomplete()
    }

/**
 * Ends the round after a wipe or sign-out changed the recovery boundary. A start that came after the round gets a
 * round of its own, which the boundary ends before any runtime start while it stays closed, so the final release names
 * the newest start, the only one the service accepts (#6381). Removing one account must not end the retries that the
 * others still rely on.
 */
private fun NotificationRuntimeBootstrapSnapshot.decideBoundaryChanged(): NotificationRuntimeBootstrapDecision {
    val newerStart = latestStartId > attemptedStartId
    return NotificationRuntimeBootstrapDecision(
        action =
            when {
                newerStart -> NotificationRuntimeBootstrapAction.Continue
                backgroundConnectionEnabled -> NotificationRuntimeBootstrapAction.RetryLater
                else -> NotificationRuntimeBootstrapAction.Finish
            },
        completedPushWakeGeneration = completedPushWakeGeneration,
        pendingUserOwnedStart = newerStart && pendingUserOwnedStart,
    )
}

/** Computes the next loop transition after a verified runtime start. */
private fun NotificationRuntimeBootstrapSnapshot.decideStarted(): NotificationRuntimeBootstrapDecision {
    val completedGeneration = advanceCompletedPushWakeGeneration()
    val workQueuedDuringAttempt =
        latestStartId > attemptedStartId ||
            pendingPushWakeGeneration > completedGeneration ||
            pendingNativePushRegistrationSync
    return NotificationRuntimeBootstrapDecision(
        action =
            if (workQueuedDuringAttempt) {
                NotificationRuntimeBootstrapAction.Continue
            } else {
                NotificationRuntimeBootstrapAction.Finish
            },
        completedPushWakeGeneration = completedGeneration,
        pendingUserOwnedStart = false,
    )
}

/** Routes exhausted or deferred attempts to the push-wake or non-push recovery policy. */
private fun NotificationRuntimeBootstrapSnapshot.decideIncomplete(): NotificationRuntimeBootstrapDecision =
    if (attemptedPushWakeGeneration != null) {
        decidePushWakeIncomplete()
    } else {
        decideNonPushExhaustion()
    }

/** Advances past a failed or deferred push wake and continues only when other work is queued. */
private fun NotificationRuntimeBootstrapSnapshot.decidePushWakeIncomplete(): NotificationRuntimeBootstrapDecision {
    val completedGeneration = advanceCompletedPushWakeGeneration()
    val queuedWork =
        pendingUserOwnedStart ||
            backgroundConnectionEnabled ||
            latestStartId > attemptedStartId ||
            pendingNativePushRegistrationSync ||
            pendingPushWakeGeneration > completedGeneration ||
            pendingCapabilityFallback
    return NotificationRuntimeBootstrapDecision(
        action =
            if (queuedWork) {
                NotificationRuntimeBootstrapAction.Continue
            } else {
                NotificationRuntimeBootstrapAction.Finish
            },
        completedPushWakeGeneration = completedGeneration,
        pendingUserOwnedStart = pendingUserOwnedStart && queuedWork,
        recordPendingPushWakeCatchUp = true,
    )
}

/**
 * After an exhausted non-push round, runs newer work at once, retries a wanted connection later, and
 * stops otherwise.
 */
private fun NotificationRuntimeBootstrapSnapshot.decideNonPushExhaustion(): NotificationRuntimeBootstrapDecision {
    val workQueuedDuringAttempt =
        latestStartId > attemptedStartId || pendingPushWakeGeneration > completedPushWakeGeneration
    return NotificationRuntimeBootstrapDecision(
        action =
            when {
                workQueuedDuringAttempt -> NotificationRuntimeBootstrapAction.Continue
                backgroundConnectionEnabled -> NotificationRuntimeBootstrapAction.RetryLater
                else -> NotificationRuntimeBootstrapAction.StopAfterExhaustion
            },
        completedPushWakeGeneration = completedPushWakeGeneration,
        pendingUserOwnedStart = pendingUserOwnedStart && workQueuedDuringAttempt,
    )
}

/** Advances the completed push-wake watermark while guarding against Long.MAX_VALUE wraparound. */
private fun NotificationRuntimeBootstrapSnapshot.advanceCompletedPushWakeGeneration(): Long =
    attemptedPushWakeGeneration
        ?.takeIf { it <= pendingPushWakeGeneration }
        ?: completedPushWakeGeneration

/**
 * Owns the bounded retry contract for a foreground-service notification-runtime bootstrap.
 *
 * The caller still owns Android service lifecycle and start-request coalescing. Keeping retry
 * progression here makes transient failure, exhaustion, cancellation, and destructive-wipe
 * fencing deterministic without constructing an Activity or persisting protocol state.
 */
internal class NotificationRuntimeSupervisor(
    private val policy: NotificationRuntimeRetryPolicy = NotificationRuntimeRetryPolicy(),
    private val waitBeforeRetry: suspend (Long) -> Unit = { delay(it) },
) {
    /** Supervises a runtime startup block that always starts runtime unless it throws. */
    suspend fun supervise(
        recoveryAllowed: () -> Boolean,
        startRuntime: suspend () -> Unit,
        onAttemptFailed: (attempt: Int, retryDelayMillis: Long?, failureClass: String) -> Unit = { _, _, _ -> },
    ): NotificationRuntimeSupervisionOutcome =
        superviseAttempt(
            recoveryAllowed = recoveryAllowed,
            startRuntime = {
                startRuntime()
                true
            },
            onAttemptFailed = onAttemptFailed,
        )

    /** Supervises a startup block returning false when push recovery was deferred without starting runtime. */
    suspend fun superviseAttempt(
        recoveryAllowed: () -> Boolean,
        startRuntime: suspend () -> Boolean,
        onAttemptFailed: (attempt: Int, retryDelayMillis: Long?, failureClass: String) -> Unit = { _, _, _ -> },
    ): NotificationRuntimeSupervisionOutcome {
        var retryDelayMillis = policy.initialDelayMillis
        var attempt = 0
        var outcome: NotificationRuntimeSupervisionOutcome? = null
        while (outcome == null && attempt < policy.maxAttempts) {
            attempt += 1
            if (!recoveryAllowed()) {
                outcome = NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = attempt - 1)
            } else {
                val result = runCatching { startRuntime() }
                val failure = result.exceptionOrNull()
                rethrowFatalNotificationRuntimeFailure(failure)
                if (failure == null) {
                    outcome =
                        when {
                            !recoveryAllowed() ->
                                NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = attempt)
                            result.getOrDefault(false) ->
                                NotificationRuntimeSupervisionOutcome.Started(attempts = attempt)
                            else -> NotificationRuntimeSupervisionOutcome.Deferred
                        }
                } else {
                    val failureClass = failure.javaClass.simpleName.ifBlank { "UnknownFailure" }
                    when {
                        !recoveryAllowed() -> {
                            outcome = NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = attempt)
                        }
                        attempt == policy.maxAttempts -> {
                            onAttemptFailed(attempt, null, failureClass)
                            outcome =
                                NotificationRuntimeSupervisionOutcome.Exhausted(
                                    attempts = attempt,
                                    failureClass = failureClass,
                                )
                        }
                        else -> {
                            onAttemptFailed(attempt, retryDelayMillis, failureClass)
                            waitBeforeRetry(retryDelayMillis)
                            retryDelayMillis = (retryDelayMillis * 2L).coerceAtMost(policy.maxDelayMillis)
                        }
                    }
                }
            }
        }
        return checkNotNull(outcome)
    }
}

private fun rethrowFatalNotificationRuntimeFailure(failure: Throwable?) {
    when (failure) {
        is CancellationException -> throw failure
        is VirtualMachineError,
        is LinkageError,
        is ThreadDeath,
        -> throw failure
        else -> Unit
    }
}
