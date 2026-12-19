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
): Boolean? =
    eligibilityState.backupScheduleEligibility(account)
        ?: rereadBackupScheduleEligibility(account, ioDispatcher)

/** Re-checks one read-failed account against the currently owned runtime without bypassing active setup. */
private suspend fun AccountSetupCoordinator.rereadBackupScheduleEligibility(
    account: AccountSummaryFfi,
    ioDispatcher: CoroutineDispatcher,
): Boolean? {
    val accountRef = account.label
    val owner = appStateForBackupSetup.captureHostPerformanceRuntimeOwner()
    return when {
        controller?.account == accountRef -> false
        owner == null -> null
        else -> rereadOnboardingForOwner(account, owner, ioDispatcher)
    }
}

/** Re-reads recovery status off the main thread and updates cached eligibility only if ownership still holds. */
private suspend fun AccountSetupCoordinator.rereadOnboardingForOwner(
    account: AccountSummaryFfi,
    owner: HostPerformanceRuntimeOwner,
    ioDispatcher: CoroutineDispatcher,
): Boolean? {
    val accountRef = account.label
    val recoveryRead =
        withContext(ioDispatcher) {
            runCatchingCancellable { owner.runtime.marmot.onboardingRecoveryRequired(accountRef) }
        }
    return when {
        !appStateForBackupSetup.ownsHostPerformanceRuntimeOwner(owner) -> null
        controller?.account == accountRef -> false
        !eligibilityState.isReadFailed(accountRef) -> eligibilityState.backupScheduleEligibility(account)
        recoveryRead.isFailure -> null
        recoveryRead.getOrThrow() -> {
            eligibilityState.markRecoveryRequired(accountRef)
            false
        }
        else -> rereadOnboardingSnapshotForOwner(account, owner, ioDispatcher)
    }
}

/** Re-reads the onboarding checkpoint off the main thread while preserving setup and ownership guards. */
private suspend fun AccountSetupCoordinator.rereadOnboardingSnapshotForOwner(
    account: AccountSummaryFfi,
    owner: HostPerformanceRuntimeOwner,
    ioDispatcher: CoroutineDispatcher,
): Boolean? {
    val accountRef = account.label
    val snapshotRead =
        withContext(ioDispatcher) {
            runCatchingCancellable { owner.runtime.marmot.onboardingSnapshot(accountRef) }
        }
    return when {
        !appStateForBackupSetup.ownsHostPerformanceRuntimeOwner(owner) -> null
        controller?.account == accountRef -> false
        !eligibilityState.isReadFailed(accountRef) -> eligibilityState.backupScheduleEligibility(account)
        snapshotRead.isFailure -> null
        snapshotRead.getOrNull()?.requiresSetup() == true -> {
            eligibilityState.markPending(accountRef)
            false
        }
        else -> {
            eligibilityState.markReady(accountRef, owner.generation, owner.runtime.marmot)
            true
        }
    }
}
