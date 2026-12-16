package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Coordinates off-main push-wake generation reads and the single-flight independent drain.
 *
 * Lifecycle callbacks (unlock, connectivity changes, and drain completion) execute on Main and
 * must not acquire [dev.ipf.whitenoise.android.notifications.PushTokenStore.LOCK] inline. This
 * scheduler coalesces overlapping requests atomically under [requestLock], reads durable wake
 * state through [readPendingPushWakeGeneration] on [pushWakeStorageDispatcher], and drops stale
 * results across teardown, runtime or account replacement, and concurrent wake acknowledgements.
 */
internal class PushWakeDrainScheduler(
    private val pushWakeStorageDispatcher: CoroutineDispatcher,
    private val schedulePushWakeRecovery: () -> Boolean,
    private val notificationScope: CoroutineScope,
    private val host: PushWakeRecoveryHost,
    private val circuit: NotificationPushWakeRecoveryCircuit,
    private val readPendingPushWakeGeneration: suspend () -> Long?,
) {
    private val pushWakeCatchUpDrainJob = NotificationJobSlot()
    private val drainScheduleJob = NotificationJobSlot()
    private val drainScheduleGuard = StalenessGuard()
    private val requestLock = Any()
    private var pendingRequest: DrainScheduleRequest? = null
    private var maxAcknowledgedGeneration = 0L
    private var tornDown = false

    /** Reports whether an independent push-wake drain is still running. */
    fun isDrainActive(): Boolean = pushWakeCatchUpDrainJob.isActive()

    /** Cancels in-flight schedule probes and any active drain, waiting for both to settle. */
    suspend fun cancelAndJoin() {
        synchronized(requestLock) {
            tornDown = true
            pendingRequest = null
            drainScheduleGuard.advance()
        }
        drainScheduleJob.cancelAndJoin()
        pushWakeCatchUpDrainJob.cancelAndJoin()
    }

    /** Records an accepted wake acknowledgement so only reads at or below it are discarded. */
    fun invalidatePendingScheduleForGeneration(acknowledgedGeneration: Long) {
        if (acknowledgedGeneration <= 0L) return
        synchronized(requestLock) {
            if (acknowledgedGeneration > maxAcknowledgedGeneration) {
                maxAcknowledgedGeneration = acknowledgedGeneration
            }
        }
    }

    /** Enqueues a coalesced off-main check to schedule durable backup and an independent drain. */
    fun schedule() {
        if (host.networkNotificationRecoverySuppressed) return
        synchronized(requestLock) {
            tornDown = false
            pendingRequest = DrainScheduleRequest.Full
            drainScheduleGuard.advance()
        }
        startWorkerIfNeeded()
    }

    /** Launches one coalesced worker to evaluate retained schedule requests off-main. */
    private fun startWorkerIfNeeded() {
        val hasPending = synchronized(requestLock) { !tornDown && pendingRequest != null }
        if (!hasPending || host.networkNotificationRecoverySuppressed) return
        drainScheduleJob.startIfInactive {
            notificationScope
                .launch {
                    drainScheduleRequests()
                }.also { workerJob ->
                    workerJob.invokeOnCompletion { cause ->
                        val cancelledForTeardown =
                            cause is CancellationException || synchronized(requestLock) { tornDown }
                        val morePending = synchronized(requestLock) { pendingRequest != null }
                        if (!cancelledForTeardown && morePending && !host.networkNotificationRecoverySuppressed) {
                            notificationScope.launch {
                                // Completion can run inline while the job slot lock is held.
                                yield()
                                startWorkerIfNeeded()
                            }
                        }
                    }
                }
        }
    }

    /** Drains coalesced requests off-main, discarding any read invalidated before resumption. */
    private suspend fun drainScheduleRequests() {
        while (true) {
            val (request, owner) = pollRequestAndCaptureOwner() ?: return
            if (host.networkNotificationRecoverySuppressed) return
            val pendingPushWakeGeneration = readPendingPushWakeGeneration()
            if (
                pendingPushWakeGeneration != null &&
                isOwnerAndGenerationCurrent(owner, pendingPushWakeGeneration) &&
                request.shouldEvaluate(pendingPushWakeGeneration, host.validatedConnectivityRecoveryGeneration)
            ) {
                evaluateDrain(pendingPushWakeGeneration)
            }
        }
    }

    /** Atomically dequeues the pending request and captures its matching guard and owner state. */
    private fun pollRequestAndCaptureOwner(): Pair<DrainScheduleRequest, DrainScheduleOwner>? =
        synchronized(requestLock) {
            val request = pendingRequest ?: return@synchronized null
            pendingRequest = null
            request to
                DrainScheduleOwner(
                    scheduleGeneration = drainScheduleGuard.capture(),
                    acknowledgedGeneration = maxAcknowledgedGeneration,
                    runtimeGeneration = host.runtimeGeneration,
                    activeAccountRef = host.activeAccountRef,
                    recoveryGeneration = host.notificationRuntimeRecoveryGeneration(),
                )
        }

    /** Starts push-wake catch-up only when network recovery does not own the receiver. */
    private fun evaluateDrain(pendingPushWakeGeneration: Long) {
        if (pendingPushWakeGeneration != 0L && !host.networkNotificationRecoverySuppressed) {
            notificationScope.launch(pushWakeStorageDispatcher) { schedulePushWakeRecovery() }
        }
        val networkGeneration = host.validatedConnectivityRecoveryGeneration
        val runtimeUnavailable =
            host.networkNotificationRecoverySuppressed ||
                pendingPushWakeGeneration == 0L ||
                host.networkRecoveryActive
        val triggerAlreadyConsumed =
            !circuit.allowsIndependentDrain(
                networkGeneration = networkGeneration,
                pushWakeGeneration = pendingPushWakeGeneration,
            )
        if (runtimeUnavailable || triggerAlreadyConsumed) {
            return
        }
        pushWakeCatchUpDrainJob.startIfInactive {
            notificationScope
                .launch {
                    if (
                        circuit.claimIndependentDrain(
                            networkGeneration = networkGeneration,
                            pushWakeGeneration = pendingPushWakeGeneration,
                        )
                    ) {
                        host.ensureNotificationRuntimeStarted()
                    }
                }.also { drainJob ->
                    drainJob.invokeOnCompletion { cause ->
                        val cancelledForTeardown =
                            cause is CancellationException || synchronized(requestLock) { tornDown }
                        if (!cancelledForTeardown && !host.networkNotificationRecoverySuppressed) {
                            enqueueAfterDrainFollowUp(
                                completedPushWakeGeneration = pendingPushWakeGeneration,
                                completedNetworkGeneration = networkGeneration,
                            )
                        }
                    }
                }
        }
    }

    /** Queues an off-main re-check after a drain finishes without blocking the completing thread. */
    private fun enqueueAfterDrainFollowUp(
        completedPushWakeGeneration: Long,
        completedNetworkGeneration: Long,
    ) {
        val followUp =
            DrainScheduleRequest.AfterDrain(
                completedPushWakeGeneration = completedPushWakeGeneration,
                completedNetworkGeneration = completedNetworkGeneration,
            )
        synchronized(requestLock) {
            if (tornDown) return
            if (pendingRequest !== DrainScheduleRequest.Full) {
                pendingRequest = followUp
            }
        }
        notificationScope.launch {
            // Completion can run inline while the job slot lock is held.
            yield()
            startWorkerIfNeeded()
        }
    }

    /** Confirms owner epochs stayed current and the read generation was not acknowledged mid-flight. */
    private fun isOwnerAndGenerationCurrent(
        owner: DrainScheduleOwner,
        pendingPushWakeGeneration: Long,
    ): Boolean {
        val currentAcknowledged = synchronized(requestLock) { maxAcknowledgedGeneration }
        val acknowledgedDuringRead =
            pendingPushWakeGeneration != 0L &&
                currentAcknowledged > owner.acknowledgedGeneration &&
                pendingPushWakeGeneration <= currentAcknowledged
        return !acknowledgedDuringRead &&
            drainScheduleGuard.isCurrent(owner.scheduleGeneration) &&
            host.runtimeGeneration == owner.runtimeGeneration &&
            host.activeAccountRef == owner.activeAccountRef &&
            host.notificationRuntimeRecoveryAllowed(owner.recoveryGeneration)
    }

    private data class DrainScheduleOwner(
        val scheduleGeneration: Long,
        val acknowledgedGeneration: Long,
        val runtimeGeneration: Int,
        val activeAccountRef: String?,
        val recoveryGeneration: Long,
    )
}

private sealed interface DrainScheduleRequest {
    data object Full : DrainScheduleRequest

    data class AfterDrain(
        val completedPushWakeGeneration: Long,
        val completedNetworkGeneration: Long,
    ) : DrainScheduleRequest
}

/** Filters completion follow-ups so unchanged triggers do not re-enqueue durable work. */
private fun DrainScheduleRequest.shouldEvaluate(
    pendingPushWakeGeneration: Long,
    currentNetworkGeneration: Long,
): Boolean =
    when (this) {
        DrainScheduleRequest.Full -> true
        is DrainScheduleRequest.AfterDrain ->
            pendingPushWakeGeneration != 0L &&
                (
                    pendingPushWakeGeneration != completedPushWakeGeneration ||
                        currentNetworkGeneration != completedNetworkGeneration
                )
    }
