package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Bridges [WhiteNoiseAppState] hooks into [PushWakeRecoveryController], holding a wake lease during catch-up. */
internal fun WhiteNoiseAppState.pushWakeRecoveryHost(isNetworkRecoveryActive: () -> Boolean): PushWakeRecoveryHost {
    val appState = this
    return object : PushWakeRecoveryHost {
        override val activeAccountRef get() = appState.activeAccountRef
        override val runtimeGeneration get() = appState.runtimeGeneration
        override val phase get() = appState.phase
        override val appInForeground get() = appState.appInForeground
        override val bootstrapCompleted get() = appState.bootstrapCompleted
        override val networkNotificationRecoverySuppressed get() = appState.networkNotificationRecoverySuppressed
        override val validatedConnectivityRecoveryGeneration
            get() = network.validatedConnectivityRecoveryGenerationMutable.value
        override val networkRecoveryActive get() = isNetworkRecoveryActive()

        override fun captureNetworkGeneration(): Long = network.connectivitySignalOwner.captureNetworkGeneration()

        override fun isNetworkGenerationCurrent(generation: Long): Boolean {
            val owner = network.connectivitySignalOwner
            return owner.isNetworkGenerationCurrent(generation)
        }

        override fun recordStartupRelayCatchUpReady() = performanceTrace.recordStartupRelayCatchUpReady()

        override suspend fun <T> marmotTransfer(
            traceSection: String,
            block: suspend MarmotInterface.() -> T,
        ): T = withMaintenanceWakeLease { appState.marmotTransfer(traceSection, block) }

        override fun notificationRuntimeRecoveryGeneration(): Long = appState.notificationRuntimeRecoveryGeneration()

        override fun notificationRuntimeRecoveryAllowed(generation: Long): Boolean {
            val allowed = appState.notificationRuntimeRecoveryAllowed(generation)
            return allowed
        }

        override suspend fun ensureNotificationRuntimeStartedAndAwaitPushDrain(): Boolean {
            val drained = appState.ensureNotificationRuntimeStartedAndAwaitPushDrain()
            return drained
        }

        override suspend fun ensureNotificationRuntimeStarted(): Boolean = appState.ensureNotificationRuntimeStarted()

        override suspend fun syncNativePushRegistrationIfEnabled(): Boolean {
            val synced = appState.syncNativePushRegistrationIfEnabled()
            return synced
        }

        override suspend fun isNativePushAlreadySyncedForCurrentToken(token: String): Boolean {
            val delivery = notificationDelivery
            return delivery.isAlreadySyncedForCurrentToken(token)
        }
    }
}

/** Runs one shared account catch-up; see [PushWakeRecoveryController.catchUpAccounts]. */
suspend fun WhiteNoiseAppState.catchUpAccounts() {
    pushWakeRecovery.catchUpAccounts()
}

/** Starts the process-owned chat-list catch-up shared by callers for the same identity. */
@Suppress("MaxLineLength")
internal fun WhiteNoiseAppState.launchCatchUpAccounts(): Deferred<AccountCatchUpResult> = pushWakeRecovery.launchCatchUpAccounts()

/** Best-effort catch-up when the app returns to the foreground. */
suspend fun WhiteNoiseAppState.catchUpAfterForegroundActivation() {
    pushWakeRecovery.catchUpAfterForegroundActivation()
}

/** Fences teardown while preserving existing screen-lock notification redaction. */
internal fun WhiteNoiseAppState.pushWakeRecoveryAllowed(): Boolean = pushWakeRecovery.pushWakeRecoveryAllowed()

/** Acknowledges the foreground-service instance that currently owns background runtime. */
@Suppress("MaxLineLength")
internal fun WhiteNoiseAppState.acknowledgePushWakeServiceOwner(owner: Any) = pushWakeRecovery.acknowledgePushWakeServiceOwner(owner)

/** Releases only the matching service lease. */
@Suppress("MaxLineLength")
internal fun WhiteNoiseAppState.releasePushWakeServiceOwner(owner: Any) = pushWakeRecovery.releasePushWakeServiceOwner(owner)

/** Accepts a process-owned drain only while an Activity or acknowledged service owns its lifetime. */
internal fun WhiteNoiseAppState.acceptPushWakeRecovery(): Boolean = pushWakeRecovery.acceptPushWakeRecovery()

/** Runs one bounded push-wake recovery attempt; returns false when skipped or deferred without starting runtime. */
internal suspend fun WhiteNoiseAppState.runPushWakeRecoveryAttempt(): Boolean =
    withMaintenanceWakeLease {
        try {
            pushWakeRecovery.runPushWakeRecoveryAttempt()
        } finally {
            // Cancellation can arrive after the worker has committed an incoming message.
            withContext(NonCancellable) { retentionWakes.afterBackgroundChange(this@runPushWakeRecoveryAttempt) }
        }
    }

/** Outcome of one best-effort native catch-up attempt on `marmotTransfer`. */
internal enum class AccountCatchUpAttemptOutcome {
    Succeeded,
    Failed,
    SkippedBeforeNative,
}

/** Maps a catch-up attempt outcome to the corresponding performance diagnostic result. */
internal fun AccountCatchUpAttemptOutcome.performanceResult(): PerformanceResult =
    when (this) {
        AccountCatchUpAttemptOutcome.Succeeded -> PerformanceResult.SUCCESS
        AccountCatchUpAttemptOutcome.Failed -> PerformanceResult.FAILURE
        AccountCatchUpAttemptOutcome.SkippedBeforeNative -> PerformanceResult.DROPPED
    }

/**
 * Runs native catch-up on `marmotTransfer`, rechecking [stillCurrent] once a transfer slot is acquired, and
 * records the pass's ID in [drains] so a push wake can end on its drain marker.
 */
internal suspend fun PushWakeRecoveryHost.runBestEffortCatchUp(
    stillCurrent: () -> Boolean,
    drains: CatchUpDrainMarkers? = null,
): AccountCatchUpAttemptOutcome =
    runCatchingCancellable {
        marmotTransfer(MarmotTraceSection.CATCH_UP) {
            if (!stillCurrent()) return@marmotTransfer AccountCatchUpAttemptOutcome.SkippedBeforeNative
            val startSequence = drains?.beginCatchUp()
            val catchUpId = catchUpAccountsWithId()
            startSequence?.let { drains.issued(it, this, catchUpId) }
            AccountCatchUpAttemptOutcome.Succeeded
        }
    }.onFailure {
        appStateDebug(it) { "catchUpAccounts failed: ${it.readableMessage()}" }
    }.getOrDefault(AccountCatchUpAttemptOutcome.Failed)
