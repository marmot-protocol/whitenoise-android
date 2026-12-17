package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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
    try {
        pushWakeRecovery.runPushWakeRecoveryAttempt()
    } finally {
        // Cancellation can arrive after the worker has committed an incoming message.
        withContext(NonCancellable) { retentionWakes.afterBackgroundChange(this@runPushWakeRecoveryAttempt) }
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

/** Runs native catch-up on `marmotTransfer`, rechecking [stillCurrent] once a transfer slot is acquired. */
@Suppress("MaxLineLength") // Kept on one line by ktlint's signature rule.
internal suspend fun PushWakeRecoveryHost.runBestEffortCatchUp(stillCurrent: () -> Boolean): AccountCatchUpAttemptOutcome =
    runCatchingCancellable {
        marmotTransfer(MarmotTraceSection.CATCH_UP) {
            if (!stillCurrent()) return@marmotTransfer AccountCatchUpAttemptOutcome.SkippedBeforeNative
            catchUpAccounts()
            AccountCatchUpAttemptOutcome.Succeeded
        }
    }.onFailure {
        appStateDebug(it) { "catchUpAccounts failed: ${it.readableMessage()}" }
    }.getOrDefault(AccountCatchUpAttemptOutcome.Failed)
