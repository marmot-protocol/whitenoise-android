package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.work.WorkManager
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnostics
import dev.ipf.whitenoise.android.media.ImageSearchCache
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.cancelAccountNotificationActions
import dev.ipf.whitenoise.android.notifications.clearNotificationEmojiArtwork
import dev.ipf.whitenoise.android.notifications.groupChannelShortcutIds
import dev.ipf.whitenoise.android.notifications.removeAccount
import dev.ipf.whitenoise.android.ui.common.clearOwnedSensitiveClipboard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Clears process-wide image and web image-search caches at account boundaries. */
internal fun clearProcessImageCaches() {
    AvatarImageLoader.clearStoredAvatars()
    GroupAvatarImageLoader.clear()
    ImageSearchCache.shared.clear()
}

/** Plain sign-out: clears owned sensitive clipboard copies, stops queued actions and retires session media. */
internal suspend fun WhiteNoiseAppState.clearSignedOutAccountResidue(accountRef: String): Boolean {
    ImageSearchCache.shared.clear()
    attemptResidueCleanup("clipboard") { clearOwnedSensitiveClipboard(appContext) }
    cancelNotificationActionsFor(accountRef)
    return wipeSignedOutMedia(accountRef)
}

/**
 * Sign Out & Wipe: after the account's notification channels are deleted, clears any owned sensitive clipboard, drops
 * its kept-unlinked safety marker, notification routing, queued attachment transfers and notification
 * actions, and staged diagnostic exports, then prunes finished work so no cancelled row keeps the account's
 * identifiers. One failing store never stops the others.
 */
internal suspend fun WhiteNoiseAppState.clearWipedAccountResidue(
    wipedRef: String,
    wipedShareAccount: String?,
    knownGroupIds: Set<String>,
): WipeFailureItem? {
    ImageSearchCache.shared.clear()
    attemptResidueCleanup("clipboard") { clearOwnedSensitiveClipboard(appContext) }
    val editorCleanup = purgeWipedAccountSources(wipedRef, wipedShareAccount)
    val departing = AccountResidueMatch.departing(wipedRef, wipedShareAccount)
    val wipingLastAccount = accounts.none { !departing.label(it.label) }
    withContext(NonCancellable + Dispatchers.IO) {
        attemptResidueCleanup("notification routing") {
            val groupIds = knownGroupIds + conversationVibrationPreferences.groupIdsForAccount(wipedRef)
            conversationNotificationRouting.forgetShortcuts(groupChannelShortcutIds(wipedRef, groupIds))
        }
        attemptResidueCleanup("attachment work") { cancelAccountAttachmentWork(appContext, wipedRef) }
        attemptResidueCleanup("notification action") { cancelAccountNotificationActions(appContext, wipedRef) }
        attemptResidueCleanup("kept unlinked account") { removeKeptUnlinkedAccounts(departing) }
        accountResidueStores().forEach { store ->
            attemptResidueCleanup("account choice") { store.removeAccounts(departing) }
        }
        attemptResidueCleanup("diagnostic export") { clearAuditAndDictationLogShares(appContext.cacheDir) }
        if (wipingLastAccount) {
            clearLastAccountDeviceResidue(appContext)
        }
        // Nothing reads a finished row back, and cancelled rows hold the account label and chat ids in plaintext.
        attemptResidueCleanup("finished work") {
            WorkManager
                .getInstance(appContext)
                .pruneWork()
                .result
                .get()
        }
    }
    return editorCleanup.failure
}

/**
 * Clears a confirmed wipe's settings after earlier saves finish. Retire the separate auto-read file's choices before
 * clearing the departing account's import marker, so nothing can reimport them.
 */
internal suspend fun WhiteNoiseAppState.removeWipedScopedSettings(
    account: String,
    shareAccount: String?,
): Result<Unit> =
    scopedSettings.saveOrder.withLock {
        val match = AccountResidueMatch.departing(account, shareAccount)
        runCatchingCancellable {
            removeWipedLegacyAutoRead(match)
            removeScopedSettings(match).getOrThrow()
        }
    }

/** Replays per-account cleanup for a successful, still-current native inventory, keeping signed-out accounts. */
internal fun WhiteNoiseAppState.scheduleAccountResidueReconciliation(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    scheduleDisplayAvatarAccountReconciliation(accounts, accountListToken)
    retryAccountWipeCleanup(accounts, accountListToken)
    scheduleScopedSettingsMigration(accounts, accountListToken)
    val absent = AccountResidueMatch.absentFrom(accounts)
    mutationsScope.launch(Dispatchers.IO) {
        accountResidueStores().forEach { store ->
            attemptResidueCleanup("account choice retention") {
                accountListLifetime.runIfCurrent(accountListToken) { store.removeAccounts(absent) }
            }
        }
        // Outside runIfCurrent: holding its monitor while waiting for the commit lock could deadlock Main.
        attemptResidueCleanup("scoped settings retention") {
            removeScopedSettings(absent) { accountListLifetime.isCurrent(accountListToken) }.getOrThrow()
        }
        // Routing keys are one-way digests of account and chat, so only an empty device can clear them wholesale.
        if (accounts.isEmpty()) {
            attemptResidueCleanup("notification routing retention") {
                accountListLifetime.runIfCurrent(accountListToken) { conversationNotificationRouting.forgetAll() }
            }
            attemptResidueCleanup("notification emoji retention") {
                accountListLifetime.runIfCurrent(accountListToken) { clearNotificationEmojiArtwork(appContext) }
            }
        }
    }
}

/** Clears device-wide diagnostics and cached notification emoji artwork once the last account is wiped (#5398). */
private fun WhiteNoiseAppState.clearLastAccountDeviceResidue(context: Context) {
    attemptResidueCleanup("dictation diagnostics") { DictationDiagnostics.wipe(context.noBackupFilesDir) }
    attemptResidueCleanup("dm-creation diagnostics") { DmCreationDiagnostics.wipe(context.noBackupFilesDir) }
    attemptResidueCleanup("performance diagnostics") { PerformanceDiagnostics.clearStoredLog(context.filesDir) }
    attemptResidueCleanup("startup diagnostics") { StartupDiagnostics.clear(context) }
    attemptResidueCleanup("notification emoji") { clearNotificationEmojiArtwork(context) }
}

private suspend fun WhiteNoiseAppState.cancelNotificationActionsFor(accountRef: String) {
    withContext(NonCancellable + Dispatchers.IO) {
        attemptResidueCleanup("notification action") { cancelAccountNotificationActions(appContext, accountRef) }
        attemptResidueCleanup("notification tokens") {
            NotificationTapTokens.create(appContext).removeAccount(accountRef)
        }
    }
}

/** Failures stay identifier-free and never interrupt sign-out; account retention retries on the next list. */
internal inline fun attemptResidueCleanup(
    area: String,
    cleanup: () -> Unit,
) {
    runCatching(cleanup).onFailure { appStateDebug { "$area cleanup failed: ${it.javaClass.simpleName}" } }
}
