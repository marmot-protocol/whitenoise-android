package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates off-main push-wake generation reads and the single-flight independent drain.
 *
 * Lifecycle callbacks (unlock, connectivity changes, and drain completion) execute on Main and
 * must not acquire [dev.ipf.whitenoise.android.notifications.PushTokenStore.LOCK] inline. This
 * scheduler coalesces overlapping requests, reads durable wake state through
 * [readPendingPushWakeGeneration] on [pushWakeStorageDispatcher], and drops stale results across
 * teardown, runtime or account replacement, and concurrent wake acknowledgements.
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
    private val pendingRequest = AtomicReference<DrainScheduleRequest?>(null)

    /** Reports whether an independent push-wake drain is still running. */
    fun isDrainActive(): Boolean = pushWakeCatchUpDrainJob.isActive()

    /** Cancels in-flight schedule probes and any active drain, waiting for both to settle. */
    suspend fun cancelAndJoin() {
        pendingRequest.set(null)
        drainScheduleGuard.advance()
        drainScheduleJob.cancelAndJoin()
        pushWakeCatchUpDrainJob.cancelAndJoin()
    }

    /** Invalidates any in-flight schedule read after a durable wake acknowledgement commits. */
    fun invalidatePendingSchedule() {
        drainScheduleGuard.advance()
    }

    /** Enqueues a coalesced off-main check to schedule durable backup and an independent drain. */
    fun schedule() {
        if (host.networkNotificationRecoverySuppressed) return
        pendingRequest.set(DrainScheduleRequest.Full)
        drainScheduleGuard.advance()
        startWorkerIfNeeded()
    }

    /** Launches one coalesced worker to evaluate retained schedule requests off-main. */
    private fun startWorkerIfNeeded() {
        if (pendingRequest.get() == null || host.networkNotificationRecoverySuppressed) return
        drainScheduleJob.startIfInactive {
            notificationScope
                .launch {
                    drainScheduleRequests()
                }.also { workerJob ->
                    workerJob.invokeOnCompletion { cause ->
                        if (
                            cause == null &&
                            pendingRequest.get() != null &&
                            !host.networkNotificationRecoverySuppressed
                        ) {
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
            val request = pendingRequest.getAndSet(null) ?: return
            if (host.networkNotificationRecoverySuppressed) return
            processScheduleRequest(request)
        }
    }

    /** Reads durable wake state off-main for one request and evaluates if ownership stayed current. */
    private suspend fun processScheduleRequest(request: DrainScheduleRequest) {
        val owner = captureOwner()
        val pendingPushWakeGeneration = readPendingPushWakeGeneration() ?: return
        if (!isOwnerCurrent(owner)) return
        if (request.shouldEvaluate(pendingPushWakeGeneration, host.validatedConnectivityRecoveryGeneration)) {
            evaluateDrain(pendingPushWakeGeneration)
        }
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
                        if (cause == null && !host.networkNotificationRecoverySuppressed) {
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
        pendingRequest.updateAndGet { current ->
            if (current === DrainScheduleRequest.Full) current else followUp
        }
        notificationScope.launch {
            // Completion can run inline while the job slot lock is held.
            yield()
            startWorkerIfNeeded()
        }
    }

    /** Captures runtime, account, recovery, and schedule epochs before suspending off-main. */
    private fun captureOwner(): DrainScheduleOwner =
        DrainScheduleOwner(
            scheduleGeneration = drainScheduleGuard.capture(),
            runtimeGeneration = host.runtimeGeneration,
            activeAccountRef = host.activeAccountRef,
            recoveryGeneration = host.notificationRuntimeRecoveryGeneration(),
        )

    /** Confirms no newer request, acknowledgement, teardown, or account/runtime switch occurred. */
    private fun isOwnerCurrent(owner: DrainScheduleOwner): Boolean =
        drainScheduleGuard.isCurrent(owner.scheduleGeneration) &&
            host.runtimeGeneration == owner.runtimeGeneration &&
            host.activeAccountRef == owner.activeAccountRef &&
            host.notificationRuntimeRecoveryAllowed(owner.recoveryGeneration)

    private data class DrainScheduleOwner(
        val scheduleGeneration: Long,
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
