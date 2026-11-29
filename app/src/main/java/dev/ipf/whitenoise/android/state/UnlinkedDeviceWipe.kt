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
    val earlierReport = pendingWipeReport
    val wiped = chosen && wipeUnlinkedAccount(accountRef)
    if (wiped && pendingWipeReport === earlierReport) {
        presentText(
            ToastMessage(
                title = AppText.Resource(R.string.device_unlinked_title),
                detail = AppText.Resource(R.string.device_unlinked_wiped_detail, listOf(name ?: accountRef)),
            ),
        )
    }
    return wiped
}

/**
 * Runs the unlinked account's removal, shown as a wipe in progress, and returns whether this device's copy is gone.
 * Stages that did not finish go to [WhiteNoiseAppState.pendingWipeReport], as they do for a manual removal.
 */
private suspend fun WhiteNoiseAppState.wipeUnlinkedAccount(accountRef: String): Boolean {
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
    return unlinkedCopyWiped(
        completion = completion,
        failed = result.isFailure,
        wasListed = wasListed,
        isListed = accounts.any { it.label == accountRef },
    )
}

/**
 * Whether an automatic wipe deleted the unlinked copy. The wipe takes the account off the list as soon as MDK has
 * deleted it, so a wipe that then throws during later cleanup still counts and the user is told.
 */
internal fun unlinkedCopyWiped(
    completion: AccountWipeCompletion?,
    failed: Boolean,
    wasListed: Boolean,
    isListed: Boolean,
): Boolean = completion?.native?.localCleanup?.completed ?: (failed && wasListed && !isListed)
