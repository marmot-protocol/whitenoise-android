package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R

/** Diverts pending account selection before legacy sign-in or chat projection starts. */
internal suspend fun WhiteNoiseAppState.routePendingAccountSetup(
    request: AccountSessionActivationRequest,
    selectionGeneration: Long,
): Boolean {
    val label = request.label
    val native = marmotOrNull()
    val epoch = runtimeGeneration
    val required =
        native != null &&
            accountSetup.routeIfPending(label, openPendingSetup = request.openPendingSetup) {
                accountSwitchHandoff.isCurrent(selectionGeneration)
            }
    if (required) {
        withAccountLifetime {
            val runtimeCurrent = marmotOrNull() === native && runtimeGeneration == epoch
            if (runtimeCurrent && accountSwitchHandoff.isCurrent(selectionGeneration)) {
                if (activeAccountRef == label) activeAccountRef = null
                if (!request.openPendingSetup ||
                    accountSetup.needsRecovery(label) ||
                    accountSetup.eligibilityState.isReadFailed(label)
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
    mayRecover: () -> Boolean = { true },
) {
    val recovered =
        runCatchingCancellable {
            if (!mayRecover() || !accountSetup.recover(accountRef, mayRecover)) return@runCatchingCancellable false
            refreshAccounts()
            true
        }.onFailure { failure ->
            appStateDebug(failure) { "onboarding checkpoint recovery failed" }
        }.getOrDefault(false)
    if (mayRecover()) {
        presentTransient(
            if (recovered) R.string.onboarding_recover_setup_success else R.string.onboarding_recover_setup_failed,
            kind = if (recovered) TransientNoticeKind.Confirmation else TransientNoticeKind.Information,
        )
    }
}
