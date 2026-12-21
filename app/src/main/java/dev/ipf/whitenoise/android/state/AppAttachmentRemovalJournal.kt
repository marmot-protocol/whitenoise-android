package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Creates the app's single active-account drain lane; every native reader captures its runtime at activation. */
internal fun WhiteNoiseAppState.createAttachmentRemovalJournal(): AttachmentRemovalJournalCoordinator =
    AttachmentRemovalJournalCoordinator(
        scope = mutationsScope,
        cursors = attachmentRemovalCursors,
        evict = { owner, removals, current -> evictAttachmentBodies(owner.label, removals, current) },
        reconcile = { owner, current -> evictAttachmentBodies(owner.label, null, current) },
        onFailure = { _, failure ->
            appStateDebug { "attachment derivative cleanup deferred: ${failure.javaClass.simpleName}" }
        },
    )

/** Activates or requests catch-up independently of display-thumbnail maintenance's foreground throttle. */
internal fun WhiteNoiseAppState.scheduleAttachmentRemovalDrain() {
    assertMainThread { "scheduleAttachmentRemovalDrain" }
    val account = accounts.firstOrNull { it.label == activeAccountRef && it.isSignedInSigningAccount() }
    val runtime = captureHostPerformanceRuntimeOwner()
    if (account == null || runtime == null || !manageStorageEligible(account.label)) {
        attachmentRemovalJournal.deactivate()
        return
    }
    val owner = AttachmentRemovalOwner(account.label, account.accountIdHex)
    attachmentRemovalJournal.activate(owner, runtime) { cursor, limit ->
        runtime.runtime.marmot.attachmentRemovals(owner.label, cursor, limit)
    }
}

/** Requests the captured mutation owner's lane, never switching a newly active account back to an old one. */
internal suspend fun WhiteNoiseAppState.requestAttachmentRemovalDrain(account: String) {
    withContext(Dispatchers.Main.immediate) {
        if (activeAccountRef == account) scheduleAttachmentRemovalDrain()
    }
}

/** Clears plain-sign-out checkpoints even though ordinary account settings deliberately survive sign-out. */
internal suspend fun WhiteNoiseAppState.clearAttachmentRemovalAccount(account: String): Boolean =
    withContext(Dispatchers.IO) {
        attemptResidueCleanup("attachment removal cursor") {
            attachmentRemovalJournal.removeAccounts(AccountResidueMatch.departing(account, null))
        }
    }

/** Repairs an interrupted sign-out after restart; absent-account cleanup alone keeps signed-out accounts. */
internal fun WhiteNoiseAppState.clearSignedOutAttachmentRemovalCursors(
    listed: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    accountListLifetime.runIfCurrent(accountListToken) {
        listed.filterNot { it.isSignedInSigningAccount() }.forEach { account ->
            attachmentRemovalJournal.removeAccounts(AccountResidueMatch.departing(account.label, account.accountIdHex))
        }
    }
}

/** Warms the successor account profile and activates its attachment-removal journal lane after a wipe. */
internal fun WhiteNoiseAppState.activatePostWipeAccount(
    next: String?,
    refreshedAccounts: List<AccountSummaryFfi>,
) {
    next?.let { label ->
        refreshedAccounts.firstOrNull { it.label == label }?.accountIdHex?.let { profiles.warmProfile(it) }
    }
    scheduleAttachmentRemovalDrain()
}

/** Suspends while attempting a platform app-data erase. */
internal typealias DeviceEraseAction = suspend () -> DeviceEraseResult

/** Stops checkpoint publication during erase admission, restoring catch-up when Android refuses or defers it. */
internal suspend fun WhiteNoiseAppState.withAttachmentRemovalErasePaused(clear: DeviceEraseAction): DeviceEraseResult {
    val pause = attachmentRemovalJournal.pause()
    var result = DeviceEraseResult.Refused
    try {
        result = clear()
        return result
    } finally {
        if (result != DeviceEraseResult.Requested) pause.close()
    }
}
