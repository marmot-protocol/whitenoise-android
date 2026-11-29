package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.launch

private const val WIPE_WHEN_UNLINKED_KEY = "wipe_when_unlinked"
private const val KEPT_UNLINKED_ACCOUNTS_KEY = "wipe_when_unlinked_kept_accounts"

/**
 * Whether an account another device unlinks is wiped from this device straight away (#4115). Off unless the user
 * turns it on, because the wipe cannot be undone. It is a device setting, so it still applies once MDK has signed
 * the account out. Turning it on leaves accounts that are already unlinked alone: the user kept those when the
 * setting was off, so only later unlinks are wiped. Those are the accounts listed as unlinked when it is turned on,
 * plus every account whose unlink was announced while it was off, in case the list in memory is older than that.
 */
internal var WhiteNoiseAppState.wipeWhenUnlinked: Boolean
    get() = preferences.getBoolean(WIPE_WHEN_UNLINKED_KEY, false)
    set(value) {
        val editor = preferences.edit().putBoolean(WIPE_WHEN_UNLINKED_KEY, value)
        if (value && !wipeWhenUnlinked) {
            val listedUnlinked = accounts.filter { it.unlinked }.map { it.label }
            editor.putStringSet(KEPT_UNLINKED_ACCOUNTS_KEY, keptUnlinkedAccounts + listedUnlinked)
        }
        editor.apply()
    }

/** Accounts the user kept after their unlink, which neither the startup sweep nor an unlink event wipes. */
private val WhiteNoiseAppState.keptUnlinkedAccounts: Set<String>
    get() = preferences.getStringSet(KEPT_UNLINKED_ACCOUNTS_KEY, null).orEmpty()

/**
 * Records that the user keeps [accountRef] after its unlink, because it was announced while [wipeWhenUnlinked] was
 * off. Turning the setting on later must not wipe it, even when the account list in memory still shows it linked.
 */
internal fun WhiteNoiseAppState.keepUnlinkedAccount(accountRef: String) {
    val kept = keptUnlinkedAccounts
    if (accountRef !in kept) preferences.edit().putStringSet(KEPT_UNLINKED_ACCOUNTS_KEY, kept + accountRef).apply()
}

/**
 * Starts wiping [accountRef] from this device after another device unlinked it, when the user chose that, and returns
 * whether it started. It does not start when the setting is off, the user kept the account, another wipe is running,
 * or the reported [copy] was already removed. The wipe runs on the app's mutation scope, as a manual removal does,
 * never on the event stream that reported the unlink: wiping the active profile stops that stream and waits for it,
 * so a wipe running inside it would wait for itself. Once done it says so, or shows the usual notice when the copy
 * is still here so the user can remove it by hand. Stages that did not finish are reported as a manual removal
 * reports them.
 */
internal fun WhiteNoiseAppState.startUnlinkedAccountWipeIfChosen(
    accountRef: String,
    copy: Long,
    name: String?,
): Boolean {
    val chosen = claimUnlinkedAccountWipe(accountRef, copy)
    if (chosen) mutationsScope.launch { finishUnlinkedAccountWipe(accountRef, copy, name) }
    return chosen
}

/**
 * Wipes, one after another, the accounts that were unlinked while this app was not running, when the user chose
 * that. Startup calls this once the account list is loaded, since the unlink event for such an account was never
 * handled: the app was closed, or stopped before the wipe could start. Accounts that were already unlinked when the
 * setting was turned on stay.
 */
internal fun WhiteNoiseAppState.wipeAccountsUnlinkedWhileAway() {
    if (!wipeWhenUnlinked) return
    val kept = keptUnlinkedAccounts
    val targets =
        accounts
            .filter { it.unlinked && it.label !in kept }
            .map { it to accountSession.copyLifetimes.capture(it.label) }
    if (targets.isEmpty()) return
    mutationsScope.launch {
        targets.forEach { (account, copy) ->
            if (claimUnlinkedAccountWipe(account.label, copy)) {
                finishUnlinkedAccountWipe(account.label, copy, unlinkedAccountName(account.accountIdHex))
            }
        }
    }
}

/**
 * Drops kept accounts that [refreshed] lists as linked again, so their next unlink is wiped like any other. Every
 * account list read calls this, including the one after signing an account back in. An account missing from the
 * list stays kept, since a list can briefly omit an account it still holds.
 */
internal fun WhiteNoiseAppState.forgetRelinkedKeptAccounts(refreshed: List<AccountSummaryFfi>) {
    val kept = keptUnlinkedAccounts
    val relinked = refreshed.filter { !it.unlinked && it.label in kept }.map { it.label }.toSet()
    if (relinked.isNotEmpty()) preferences.edit().putStringSet(KEPT_UNLINKED_ACCOUNTS_KEY, kept - relinked).apply()
}

/**
 * Marks a wipe of [accountRef] as running when the setting is on, the user did not keep the account, no other wipe
 * runs and [copy] is current.
 */
private fun WhiteNoiseAppState.claimUnlinkedAccountWipe(
    accountRef: String,
    copy: Long,
): Boolean {
    val chosen =
        wipeWhenUnlinked &&
            accountRef !in keptUnlinkedAccounts &&
            !wipeInProgress &&
            accountSession.copyLifetimes.isCurrent(accountRef, copy)
    if (chosen) wipeInProgress = true
    return chosen
}

/** Runs the wipe [startUnlinkedAccountWipeIfChosen] started and tells the user what it did. */
private suspend fun WhiteNoiseAppState.finishUnlinkedAccountWipe(
    accountRef: String,
    copy: Long,
    name: String?,
) {
    val detail =
        when (wipeUnlinkedAccount(accountRef)) {
            UnlinkedWipe.KEPT -> return announceDeviceUnlinked(accountRef, copy, name)
            UnlinkedWipe.WIPED -> R.string.device_unlinked_wiped_detail
            UnlinkedWipe.WIPED_CLEANUP_UNFINISHED -> R.string.device_unlinked_wiped_partial_detail
            UnlinkedWipe.WIPED_WITH_REPORT -> null
        }
    detail?.let {
        presentText(
            ToastMessage(
                title = AppText.Resource(R.string.device_unlinked_title),
                detail = AppText.Resource(it, listOf(name ?: accountRef)),
            ),
        )
    }
}

/** What an automatic wipe did to this device's copy of the unlinked account. */
internal enum class UnlinkedWipe {
    /** The copy is still here, so the usual notice asks the user to remove it. */
    KEPT,

    /** The copy and everything Android kept for it are gone. */
    WIPED,

    /** The copy is gone and the wipe report lists the stages that did not finish. */
    WIPED_WITH_REPORT,

    /** The copy is gone, but cleanup after the deletion threw before it could report. */
    WIPED_CLEANUP_UNFINISHED,
}

/**
 * Runs the unlinked account's removal, shown as a wipe in progress. Stages that did not finish go to
 * [WhiteNoiseAppState.pendingWipeReport], as they do for a manual removal.
 */
private suspend fun WhiteNoiseAppState.wipeUnlinkedAccount(accountRef: String): UnlinkedWipe {
    val wasListed = accounts.any { it.label == accountRef }
    val result =
        try {
            runCatchingCancellable { removeUnlinkedAccountForOutcome(accountRef) }
        } finally {
            wipeInProgress = false
        }
    val completion = result.getOrNull()
    completion?.report?.takeUnless { it.clean }?.let { pendingWipeReport = it }
    return unlinkedWipeOutcome(
        completion = completion,
        failed = result.isFailure,
        wasListed = wasListed,
        isListed = accounts.any { it.label == accountRef },
    )
}

/**
 * Classifies an automatic wipe. The wipe takes the account off the list as soon as MDK has deleted it, so a wipe
 * that then throws still deleted the copy, though its later cleanup did not finish.
 */
internal fun unlinkedWipeOutcome(
    completion: AccountWipeCompletion?,
    failed: Boolean,
    wasListed: Boolean,
    isListed: Boolean,
): UnlinkedWipe =
    when {
        completion != null && !completion.native.localCleanup.completed -> UnlinkedWipe.KEPT
        completion != null && completion.report.clean -> UnlinkedWipe.WIPED
        completion != null -> UnlinkedWipe.WIPED_WITH_REPORT
        failed && wasListed && !isListed -> UnlinkedWipe.WIPED_CLEANUP_UNFINISHED
        else -> UnlinkedWipe.KEPT
    }
