package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R

private const val WIPE_WHEN_UNLINKED_KEY = "wipe_when_unlinked"

/**
 * Whether an account another device unlinks is wiped from this device straight away (#4115). Off unless the user
 * turns it on, because the wipe cannot be undone. It is a device setting, so it still applies once MDK has signed
 * the account out.
 */
internal var WhiteNoiseAppState.wipeWhenUnlinked: Boolean
    get() = preferences.getBoolean(WIPE_WHEN_UNLINKED_KEY, false)
    set(value) = preferences.edit().putBoolean(WIPE_WHEN_UNLINKED_KEY, value).apply()

/**
 * Wipes [accountRef] from this device after another device unlinked it, when the user chose that, and says so.
 * Returns true once this device's copy is deleted, and false when the setting is off, another wipe is running, the
 * reported [copy] was already removed, or the wipe did not delete it. The caller then shows the usual notice so the
 * user can remove the account by hand. Stages that did not finish are reported as a manual removal reports them.
 */
internal suspend fun WhiteNoiseAppState.wipeUnlinkedAccountIfChosen(
    accountRef: String,
    copy: Long,
    name: String?,
): Boolean {
    val chosen = wipeWhenUnlinked && !wipeInProgress && accountSession.copyLifetimes.isCurrent(accountRef, copy)
    val wipe = if (chosen) wipeUnlinkedAccount(accountRef) else UnlinkedWipe.KEPT
    val detail =
        when (wipe) {
            UnlinkedWipe.WIPED -> R.string.device_unlinked_wiped_detail
            UnlinkedWipe.WIPED_CLEANUP_UNFINISHED -> R.string.device_unlinked_wiped_partial_detail
            UnlinkedWipe.KEPT, UnlinkedWipe.WIPED_WITH_REPORT -> null
        }
    detail?.let {
        presentText(
            ToastMessage(
                title = AppText.Resource(R.string.device_unlinked_title),
                detail = AppText.Resource(it, listOf(name ?: accountRef)),
            ),
        )
    }
    return wipe != UnlinkedWipe.KEPT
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
    wipeInProgress = true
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
