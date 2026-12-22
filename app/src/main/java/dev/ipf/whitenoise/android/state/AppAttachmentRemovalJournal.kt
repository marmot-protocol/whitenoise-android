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
internal fun WhiteNoiseAppState.scheduleAttachmentRemovalDrain(allowDuringTransition: Boolean = false) {
    assertMainThread { "scheduleAttachmentRemovalDrain" }
    val account = accounts.firstOrNull { it.label == activeAccountRef && it.isSignedInSigningAccount() }
    val runtime = captureHostPerformanceRuntimeOwner()
    val eligible = account != null && (allowDuringTransition || manageStorageEligible(account.label))
    if (!eligible || runtime == null) {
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
    // Check staleness without holding accountListLifetime.publicationLock across cursors.fileLock disk I/O.
    val isCurrent = { accountListLifetime.isCurrent(accountListToken) }
    if (!isCurrent()) return
    listed.filterNot { it.isSignedInSigningAccount() }.forEach { account ->
        if (!isCurrent()) return
        attachmentRemovalJournal.removeAccounts(
            AccountResidueMatch.departing(account.label, account.accountIdHex),
            isCurrent = isCurrent,
        )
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
    scheduleAttachmentRemovalDrain(allowDuringTransition = true)
}

/** Clears [WhiteNoiseAppState.wipeInProgress] and re-schedules the removal journal only if account state changed. */
internal fun WhiteNoiseAppState.finishWipeTransition(transitioned: Boolean) {
    wipeInProgress = false
    if (transitioned) scheduleAttachmentRemovalDrain()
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
