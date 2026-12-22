package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.HostPerformanceRuntimeOwner
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Resolves three-valued setup eligibility for backup scheduling, rereading MDK onboarding state on retry when a
 * previous read failed transiently while preserving setup and runtime-ownership guards.
 */
internal suspend fun AccountSetupCoordinator.resolveBackupScheduleEligibility(
    account: AccountSummaryFfi,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    stillCurrent: () -> Boolean = { true },
): Boolean? =
    if (stillCurrent()) {
        eligibilityState.backupScheduleEligibility(account)
            ?: rereadBackupScheduleEligibility(account, ioDispatcher, stillCurrent)
    } else {
        null
    }

/** Re-checks one read-failed account against the currently owned runtime without bypassing active setup. */
private suspend fun AccountSetupCoordinator.rereadBackupScheduleEligibility(
    account: AccountSummaryFfi,
    ioDispatcher: CoroutineDispatcher,
    stillCurrent: () -> Boolean,
): Boolean? {
    val accountRef = account.label
    val owner = appStateForBackupSetup.captureHostPerformanceRuntimeOwner()
    return when {
        controller?.account == accountRef -> false
        owner == null -> null
        else -> rereadOnboardingForOwner(account, owner, ioDispatcher, stillCurrent)
    }
}

/** Re-reads recovery status off the main thread and updates cached eligibility only if ownership still holds. */
private suspend fun AccountSetupCoordinator.rereadOnboardingForOwner(
    account: AccountSummaryFfi,
    owner: HostPerformanceRuntimeOwner,
    ioDispatcher: CoroutineDispatcher,
    stillCurrent: () -> Boolean,
): Boolean? {
    val accountRef = account.label
    val keys = accountKeys(accountRef)
    val startEpoch = eligibilityState.invalidationEpoch
    val recoveryRead =
        withContext(ioDispatcher) {
            runCatchingCancellable { owner.runtime.marmot.onboardingRecoveryRequired(accountRef) }
        }
    return when {
        !stillCurrent() || !appStateForBackupSetup.ownsHostPerformanceRuntimeOwner(owner) -> null
        controller?.account in keys -> false
        !eligibilityState.isReadFailed(accountRef, keys) -> eligibilityState.backupScheduleEligibility(account)
        recoveryRead.isFailure -> null
        recoveryRead.getOrThrow() -> {
            markRecoveryRequiredForAccount(accountRef)
            false
        }
        else -> rereadOnboardingSnapshotForOwner(account, owner, ioDispatcher, startEpoch, stillCurrent)
    }
}

/** Re-reads the onboarding checkpoint off the main thread while preserving setup and ownership guards. */
private suspend fun AccountSetupCoordinator.rereadOnboardingSnapshotForOwner(
    account: AccountSummaryFfi,
    owner: HostPerformanceRuntimeOwner,
    ioDispatcher: CoroutineDispatcher,
    startEpoch: Long,
    stillCurrent: () -> Boolean,
): Boolean? {
    val accountRef = account.label
    val keys = accountKeys(accountRef)
    val snapshotRead =
        withContext(ioDispatcher) {
            runCatchingCancellable { owner.runtime.marmot.onboardingSnapshot(accountRef) }
        }
    return when {
        !stillCurrent() || !appStateForBackupSetup.ownsHostPerformanceRuntimeOwner(owner) -> null
        controller?.account in keys -> false
        !eligibilityState.isReadFailed(accountRef, keys) -> eligibilityState.backupScheduleEligibility(account)
        snapshotRead.isFailure -> null
        snapshotRead.getOrNull()?.requiresSetup() == true -> {
            markPendingForAccount(accountRef)
            false
        }
        else -> {
            markReadyForAccount(accountRef, owner.generation, owner.runtime.marmot, expectedEpoch = startEpoch)
            true
        }
    }
}
