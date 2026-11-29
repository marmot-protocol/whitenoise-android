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
    val completion = if (chosen) wipeUnlinkedAccount(accountRef) else null
    val report = completion?.report?.takeIf { completion.native.localCleanup.completed }
    when {
        report == null -> Unit
        report.clean ->
            presentText(
                ToastMessage(
                    title = AppText.Resource(R.string.device_unlinked_title),
                    detail = AppText.Resource(R.string.device_unlinked_wiped_detail, listOf(name ?: accountRef)),
                ),
            )
        else -> pendingWipeReport = report
    }
    return report != null
}

/** Runs the unlinked account's removal, shown as a wipe in progress while it runs. */
private suspend fun WhiteNoiseAppState.wipeUnlinkedAccount(accountRef: String): AccountWipeCompletion? {
    wipeInProgress = true
    return try {
        runCatchingCancellable { removeUnlinkedAccountForOutcome(accountRef) }.getOrNull()
    } finally {
        wipeInProgress = false
    }
}
