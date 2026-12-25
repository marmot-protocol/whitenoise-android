package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.refreshAccountUnreadCounts
import dev.ipf.whitenoise.android.state.syncMaintenanceAccounts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SECOND_MILLIS = 1_000L
private const val MINUTE_MILLIS = 60 * SECOND_MILLIS

/** Waits before each reread. The first leaves startup alone; after the last, the next account refresh starts over. */
internal val SETUP_READ_RETRY_DELAYS_MILLIS =
    listOf(
        5 * SECOND_MILLIS,
        30 * SECOND_MILLIS,
        MINUTE_MILLIS,
        2 * MINUTE_MILLIS,
        5 * MINUTE_MILLIS,
        15 * MINUTE_MILLIS,
    )

/**
 * Rereads the setup state of signed-in profiles whose last read failed. Such a profile is left out of background
 * work, unread counts and quick switching, and nothing else rereads it until the account list is refreshed.
 */
internal class AccountSetupReadRetry(
    private val coordinator: AccountSetupCoordinator,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onRecovered: () -> Unit = coordinator.appStateForSetup::admitRecoveredSetupAccount,
) {
    private var job: Job? = null

    /** Replaces the running retry after new reads were accepted, and waits for nothing when none of them failed. */
    fun restart() {
        synchronized(this) {
            job?.cancel()
            job = if (coordinator.eligibilityState.hasReadFailures) scope.launch { retry() } else null
        }
    }

    /** Looks up the failed profiles only after each wait, because a refresh publishes its account list last. */
    private suspend fun retry() {
        for (wait in SETUP_READ_RETRY_DELAYS_MILLIS) {
            delay(wait)
            failedAccounts().forEach { account ->
                val eligible =
                    coordinator.resolveSetupEligibility(account, ioDispatcher) { account in failedAccounts() }
                if (eligible == true) onRecovered()
            }
            if (failedAccounts().isEmpty()) return
        }
    }

    /** Signed-in profiles with a failed read, leaving out any that is being signed out or wiped. */
    private fun failedAccounts(): List<AccountSummaryFfi> =
        coordinator.appStateForSetup.run {
            accounts.filter {
                it.isSignedInSigningAccount() &&
                    !accountSession.teardownSuppression.isSuppressed(it.label) &&
                    coordinator.eligibilityState.setupEligibility(it) == null
            }
        }
}

/** Gives a recovered profile what an account refresh would, since the account list itself did not change. */
private fun WhiteNoiseAppState.admitRecoveredSetupAccount() {
    syncMaintenanceAccounts()
    retentionWakes.invalidate()
    mutationsScope.launch { refreshAccountUnreadCounts() }
}
