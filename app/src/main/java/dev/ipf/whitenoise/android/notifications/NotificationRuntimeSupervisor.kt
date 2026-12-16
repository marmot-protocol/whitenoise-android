package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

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
}

internal enum class NotificationRuntimeBootstrapAction {
    Continue,
    Finish,
    StopAfterExhaustion,
}

internal data class NotificationRuntimeBootstrapDecision(
    val action: NotificationRuntimeBootstrapAction,
    val completedPushWakeGeneration: Long,
    val pendingUserOwnedStart: Boolean,
    val reconcileUserOwnedFailure: Boolean = false,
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
        is NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged ->
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = snapshot.completedPushWakeGeneration,
                pendingUserOwnedStart = false,
            )
        is NotificationRuntimeSupervisionOutcome.Exhausted -> snapshot.decideExhausted()
    }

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

private fun NotificationRuntimeBootstrapSnapshot.decideExhausted(): NotificationRuntimeBootstrapDecision =
    if (attemptedPushWakeGeneration != null) {
        decidePushWakeExhaustion()
    } else {
        decideNonPushExhaustion()
    }

private fun NotificationRuntimeBootstrapSnapshot.decidePushWakeExhaustion(): NotificationRuntimeBootstrapDecision {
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

private fun NotificationRuntimeBootstrapSnapshot.decideNonPushExhaustion(): NotificationRuntimeBootstrapDecision {
    val workQueuedDuringAttempt =
        latestStartId > attemptedStartId || pendingPushWakeGeneration > completedPushWakeGeneration
    return NotificationRuntimeBootstrapDecision(
        action =
            if (workQueuedDuringAttempt) {
                NotificationRuntimeBootstrapAction.Continue
            } else {
                NotificationRuntimeBootstrapAction.StopAfterExhaustion
            },
        completedPushWakeGeneration = completedPushWakeGeneration,
        pendingUserOwnedStart = pendingUserOwnedStart && workQueuedDuringAttempt,
        reconcileUserOwnedFailure = pendingUserOwnedStart && !workQueuedDuringAttempt,
    )
}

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
    suspend fun supervise(
        recoveryAllowed: () -> Boolean,
        startRuntime: suspend () -> Unit,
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
                val failure = runCatching { startRuntime() }.exceptionOrNull()
                rethrowFatalNotificationRuntimeFailure(failure)
                if (failure == null) {
                    outcome =
                        if (recoveryAllowed()) {
                            NotificationRuntimeSupervisionOutcome.Started(attempts = attempt)
                        } else {
                            NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = attempt)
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
