package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.onboarding.setup.accountKeys

/** Diverts pending account selection before legacy sign-in or chat projection starts. */
internal suspend fun WhiteNoiseAppState.routePendingAccountSetup(
    request: AccountSessionActivationRequest,
    selectionGeneration: Long,
): Boolean {
    val label = request.label
    val native = marmotOrNull()
    val epoch = runtimeGeneration
    val allowFastPath =
        request.preloadPolicy == AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS &&
            request.openPendingSetup
    val required =
        native != null &&
            accountSetup.routeIfPending(
                account = label,
                openPendingSetup = request.openPendingSetup,
                allowConfirmedReadyFastPath = allowFastPath,
            ) {
                accountSwitchHandoff.isCurrent(selectionGeneration)
            }
    if (required) {
        withAccountLifetime {
            val runtimeCurrent = marmotOrNull() === native && runtimeGeneration == epoch
            if (runtimeCurrent && accountSwitchHandoff.isCurrent(selectionGeneration)) {
                clearActiveAccountForPendingSetup(label)
                if (!request.openPendingSetup ||
                    accountSetup.needsRecovery(label) ||
                    accountSetup.eligibilityState.isReadFailed(label, accountSetup.accountKeys(label))
                ) {
                    request.onSetupUnavailable?.invoke(selectionGeneration)
                }
            }
        }
    }
    return required
}

/** Recovers the acknowledged checkpoint, then refreshes and reports against the same profile selection. */
internal suspend fun WhiteNoiseAppState.recoverSavedProfileSetup(
    accountRef: String,
    selectionEpoch: Long,
    mayRecover: () -> Boolean = { true },
) {
    val stillCurrent = { accountSwitchHandoff.isCurrent(selectionEpoch) && mayRecover() }
    val recovered =
        runCatchingCancellable {
            if (!stillCurrent() || !accountSetup.recover(accountRef, stillCurrent)) return@runCatchingCancellable false
            refreshAccounts()
            true
        }.onFailure { failure ->
            appStateDebug(failure) { "onboarding checkpoint recovery failed" }
        }.getOrDefault(false)
    if (stillCurrent()) {
        presentTransient(
            if (recovered) R.string.onboarding_recover_setup_success else R.string.onboarding_recover_setup_failed,
            kind = if (recovered) TransientNoticeKind.Confirmation else TransientNoticeKind.Information,
        )
    }
}
