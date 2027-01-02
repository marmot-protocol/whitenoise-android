package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SignOutOutcome(
    val nextActiveRef: String?,
    val phase: AppPhase,
)

/**
 * True while a confirmed sign-out hands over to a remaining signed-in profile. Sign-out reaches
 * onboarding before that profile activates, so the root shows loading in place of the signed-out welcome.
 */
internal fun WhiteNoiseAppState.signOutHandoverPending(): Boolean {
    val anotherProfileSignedIn = accounts.any { it.isSignedInSigningAccount() }
    return signOutInProgress && anotherProfileSignedIn
}

/** Rethrows cancellation after Android cleanup, preserving the native cancellation as the primary cause. */
internal suspend fun rethrowSignOutCancellation(
    native: CancellationException?,
    boundary: CancellationException?,
) {
    val cancellation = native ?: boundary
    if (cancellation != null) throw cancellation
    currentCoroutineContext().ensureActive()
}

/**
 * The active-account ref and app phase after signing [activeRef] out. Sign-out
 * is a non-destructive session switch, so if another signed-in signing account
 * remains we switch to it and stay [AppPhase.Ready]; otherwise, drop to
 * [AppPhase.Onboarding] rather than leaving a MainShell rendered with no active
 * account or reactivating a retained signed-out identity.
 */
internal fun signOutOutcome(
    accounts: List<AccountSummaryFfi>,
    activeRef: String?,
    isEligible: (AccountSummaryFfi) -> Boolean = { true },
): SignOutOutcome {
    val next = accounts.firstOrNull { it.label != activeRef && it.isSignedInSigningAccount() && isEligible(it) }?.label
    return SignOutOutcome(next, if (next == null) AppPhase.Onboarding else AppPhase.Ready)
}

/** Attempts one recovery from a stored-start refusal while the original sign-out still owns selection. */
internal suspend fun WhiteNoiseAppState.activateSignOutSuccessor(
    signedOut: String,
    next: String,
    signOutGeneration: Long,
    ownerIsCurrent: () -> Boolean,
    onActivated: () -> Unit,
): AccountSessionActivationReceipt? {
    /** Attempts the successor under the current sign-out selection and captures a refusal for one retry. */
    suspend fun activate(
        label: String,
        selection: Long,
        onRefused: ((Long) -> Unit)? = null,
    ): AccountSessionActivationReceipt? {
        val request =
            withStoredStartupSwitchPublication(
                AccountSessionActivationRequest(label, openPendingSetup = false, onStoredStartupRefused = onRefused),
            )
        return accountSession.activateAfterSignOutIfCurrent(
            selection,
            request,
            beforePrepare = { generation -> !routePendingAccountSetup(request, generation) },
            onActivated = onActivated,
            ownerIsCurrent = ownerIsCurrent,
        )
    }

    var refusedSelection: Long? = null
    val receipt = activate(next, signOutGeneration) { refusedSelection = it }
    return receipt ?: refusedSelection?.let { generation ->
        val eligible = signOutOutcome(accounts, signedOut) { !it.unlinked && accountSetup.eligible(it) }
        eligible.nextActiveRef?.let { activate(it, generation) }
    }
}

/** Settles earlier wipe receipts before choosing which remaining profile can open. */
internal suspend fun WhiteNoiseAppState.nextActiveAfterWipe(
    accounts: List<AccountSummaryFfi>,
    wipedRef: String,
    inView: String?,
): String? {
    val eligibleAccounts = accounts.filter(accountSetup::eligible)
    val selected =
        selectSuccessorAfterWipe(eligibleAccounts, wipedRef, inView) { candidate ->
            clearWipedDrafts(candidate, reportFailure = false)
        }
    if (selected == null && eligibleAccounts.any { it.label != wipedRef && it.isSignedInSigningAccount() }) {
        presentAccountWipeCleanupFailure()
    }
    return selected
}

internal fun WhiteNoiseAppState.presentAccountWipeCleanupFailure() =
    presentFailure(
        R.string.toast_couldnt_sign_in_account,
        "ACCOUNT_WIPE_CLEANUP",
        AccountWipeCleanupPending(),
        detail = AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete),
    )

/** The signed-in profile to show after [wipedRef] was wiped, preferring [inView] if it can stay open. */
internal suspend fun selectSuccessorAfterWipe(
    accounts: List<AccountSummaryFfi>,
    wipedRef: String,
    inView: String?,
    canActivate: suspend (String) -> Boolean,
): String? {
    val candidates = accounts.filter { it.label != wipedRef && it.isSignedInSigningAccount() }
    return candidates.firstOrNull { it.label == inView && canActivate(it.label) }?.label
        ?: candidates.firstOrNull { it.label != inView && canActivate(it.label) }?.label
}

/**
 * Persisted account entries that can sign through either local key material or
 * an external signer such as Amber. This is identity/signing-method inventory,
 * not a liveness or signer-reachability check: a non-running external signer is
 * still a signed-in signing account for account switchers, background sweeps,
 * and notification/account-count projections.
 */
internal fun AccountSummaryFfi.isSignedInSigningAccount(): Boolean =
    !signedOut &&
        label.isNotBlank() &&
        (localSigning || externalSigning)

/** Returns the stable identities of every locally signed-in signing account. */
internal fun List<AccountSummaryFfi>.signedInSigningAccountIds(): Set<String> =
    mapNotNullTo(mutableSetOf()) { account ->
        account.accountIdHex.takeIf { account.isSignedInSigningAccount() }
    }

/** Mirror a completed engine sign-out when its follow-up account refresh fails. */
internal fun reconcileCachedAccountsAfterSignOut(
    accounts: List<AccountSummaryFfi>,
    signedOutRef: String,
): List<AccountSummaryFfi> =
    accounts.map { account ->
        if (account.label == signedOutRef) {
            account.copy(signedOut = true, running = false)
        } else {
            account
        }
    }
