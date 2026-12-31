@file:Suppress("TooManyFunctions") // Coordinates account wipe, sign-out, and startup residue reconciliation.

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

private const val DEVICE_RESIDUE_FAILURE_REASON =
    "Some local diagnostics or notification cache files could not be removed"

/**
 * Plain sign-out keeps the account's nicknames, notes, contact pictures and chat folders for signing back in, as the
 * sign-out sheet promises (#6382). It only drops stored avatar pixels and invalidates display revisions, and Sign out
 * & wipe deletes the data itself.
 */
internal suspend fun WhiteNoiseAppState.resetContactDisplayAfterSignOut() {
    withContext(Dispatchers.IO) { AvatarImageLoader.clearStoredAvatars() }
    contactDetails.bumpContactNicknameRevision()
    profiles.revisions.resetAccounts()
}

/** Clears process-wide image and web image-search caches at account boundaries. */
internal fun clearProcessImageCaches() {
    AvatarImageLoader.clearStoredAvatars()
    GroupAvatarImageLoader.clear()
    ImageSearchCache.shared.clear()
}

/**
 * Clears account-scoped stored avatars, group avatars, and search images across an interactive signed-in
 * switch while preserving the public-profile pixel lifetime so top-bar avatars do not flicker.
 */
internal fun clearProcessImageCachesForInteractiveSwitch() {
    AvatarImageLoader.clearStoredAvatarsWithPrefix(
        dev.ipf.whitenoise.android.core.STORED_AVATAR_KEY_PREFIX,
        retirePublicProfileLifetime = false,
    )
    GroupAvatarImageLoader.clear()
    ImageSearchCache.shared.clear()
}

/** Plain sign-out: clears owned sensitive clipboard copies, stops queued actions and retires session media. */
internal suspend fun WhiteNoiseAppState.clearSignedOutAccountResidue(accountRef: String): Boolean {
    ImageSearchCache.shared.clear()
    attemptResidueCleanup("clipboard") { clearOwnedSensitiveClipboard(appContext) }
    cancelNotificationActionsFor(accountRef)
    val cursorCleared = clearAttachmentRemovalAccount(accountRef)
    val mediaCleared = wipeSignedOutMedia(accountRef)
    return cursorCleared && mediaCleared
}

/**
 * Sign Out & Wipe: after the account's notification channels are deleted, clears any owned sensitive clipboard, drops
 * its kept-unlinked safety marker, notification routing, queued attachment transfers and notification actions, and
 * staged diagnostic exports, then prunes finished work so no cancelled row keeps the account's identifiers. When
 * wiping the last account, also clears device-wide diagnostic stores (`dictation-diagnostics`, `dm-create-diagnostics`,
 * `diagnostics`, `startup_diagnostics`) and `cacheDir/notification_emoji`, recording a retry marker and reporting a
 * local wipe failure if any device-wide deletion fails. One failing store never stops the others.
 */
internal suspend fun WhiteNoiseAppState.clearWipedAccountResidue(
    wipedRef: String,
    wipedShareAccount: String?,
    knownGroupIds: Set<String>,
): WipeFailureItem? {
    evictWipedAccountSwitchCaches(wipedRef)
    ImageSearchCache.shared.clear()
    attemptResidueCleanup("clipboard") { clearOwnedSensitiveClipboard(appContext) }
    val editorCleanup = purgeWipedAccountSources(wipedRef, wipedShareAccount)
    val departing = AccountResidueMatch.departing(wipedRef, wipedShareAccount)
    val wipingLastAccount = accounts.none { !departing.label(it.label) }
    var deviceResidueFailure: WipeFailureItem? = null
    withContext(NonCancellable + Dispatchers.IO) {
        EnforcedAttachmentPolicyAccounts.forgetAccount(wipedRef, removePersisted = false)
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
        attemptResidueCleanup("diagnostic export") { clearPreparedAuditLogShares(appContext.cacheDir) }
        if (wipingLastAccount) {
            if (clearLastAccountDeviceResidue(appContext)) {
                settleDeviceResidueInWipeJournal(wipedRef)
            } else {
                recordWipedAccountDeviceResidueCleanup(wipedRef)
                deviceResidueFailure = WipeFailureItem(subject = null, reason = DEVICE_RESIDUE_FAILURE_REASON)
            }
        } else {
            recordWipedAccountDeviceResidueCleanup(wipedRef)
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
    return editorCleanup.failure ?: deviceResidueFailure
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
            val welcome = runCatchingCancellable { firstRunChats.forgetWipedAccount(account) }
            removeWipedLegacyAutoRead(match)
            removeScopedSettings(match).getOrThrow()
            welcome.getOrThrow()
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
    mutationsScope.launch(Dispatchers.IO) {
        val scan = readAccountWipeCleanup { scan() }
        val retained = scan?.entries.orEmpty().filter { !it.voiceOnly && !it.hasNativeWipeEvidence() }
        val absent = AccountResidueMatch.absentFrom(accounts, retained)
        attemptResidueCleanup("signed-out attachment cursor") {
            clearSignedOutAttachmentRemovalCursors(accounts, accountListToken)
        }
        accountResidueStores().forEach { store ->
            attemptResidueCleanup("account choice retention") {
                val outsideLock = store.removeAccountsIfCurrent
                if (outsideLock != null) {
                    outsideLock(absent) { accountListLifetime.isCurrent(accountListToken) }
                } else {
                    accountListLifetime.runIfCurrent(accountListToken) { store.removeAccounts(absent) }
                }
            }
        }
        attemptContactResidueReconciliation(accounts) { accountListLifetime.isCurrent(accountListToken) }
        // Outside runIfCurrent: holding its monitor while waiting for the commit lock could deadlock Main.
        attemptResidueCleanup("scoped settings retention") {
            removeScopedSettings(absent) { accountListLifetime.isCurrent(accountListToken) }.getOrThrow()
        }
        // Routing keys are one-way digests of account and chat, so only an empty device can clear them wholesale.
        if (absent.emptyInventory) {
            attemptResidueCleanup("notification routing retention") {
                accountListLifetime.runIfCurrent(accountListToken) { conversationNotificationRouting.forgetAll() }
            }
            attemptResidueCleanup("notification emoji retention") {
                accountListLifetime.runIfCurrent(accountListToken) { clearNotificationEmojiArtwork(appContext) }
            }
        }
        attemptResidueCleanup("last-account device residue retention") {
            reconcilePendingLastAccountDeviceResidue(accounts) { accountListLifetime.isCurrent(accountListToken) }
        }
    }
}

/** Keeps contacts when an empty inventory could be a native read failure. */
internal suspend fun WhiteNoiseAppState.attemptContactResidueReconciliation(
    accounts: List<AccountSummaryFfi>,
    isCurrent: () -> Boolean,
): Boolean {
    if (accounts.isEmpty() || !isCurrent()) return true
    val scan = readAccountWipeCleanup { scan() } ?: return false
    if (scan.hasUnreadable) return false
    val retained = scan.entries.filter { !it.voiceOnly && !it.hasNativeWipeEvidence() }
    val absent = AccountResidueMatch.absentFrom(accounts, retained)
    return attemptResidueCleanup("contact retention") {
        contactPictureStore.removeAccounts(absent, isCurrent = isCurrent)
    }
}

/**
 * Retains profile alerts and settles any deferred last-account device-residue wipe against MDK's confirmed post-wipe
 * inventory. Passes [wipedRef] so a confirmed-empty inventory still attempts cleanup even if the journal record became
 * unreadable, returning a [WipeFailureItem] on deletion failure while keeping records for recovery (#5398).
 */
internal suspend fun WhiteNoiseAppState.retainPostWipeAccountState(
    successfulAccounts: List<AccountSummaryFfi>,
    wipedRef: String,
    retainedAccountGeneration: Long,
): WipeFailureItem? {
    val isCurrent = { accountListLifetime.isCurrent(retainedAccountGeneration) }
    retainProfileAlertsForAccounts(successfulAccounts, isCurrent)
    val cleared =
        reconcilePendingLastAccountDeviceResidue(
            confirmedAccounts = successfulAccounts,
            isCurrent = isCurrent,
            knownWipedAccount = wipedRef,
        )
    return if (cleared) null else WipeFailureItem(subject = null, reason = DEVICE_RESIDUE_FAILURE_REASON)
}

/**
 * Clears device-wide diagnostic stores and cached notification emoji artwork once the last account is wiped (#5398).
 * Returns `true` only when every store cleared without error so failures remain retryable.
 */
internal fun clearLastAccountDeviceResidue(context: Context): Boolean {
    val steps =
        listOf(
            "diagnostic export" to { clearAuditAndDictationLogShares(context.cacheDir) },
            "dictation diagnostics" to { DictationDiagnostics.wipe(context.noBackupFilesDir) },
            "dm-creation diagnostics" to { DmCreationDiagnostics.wipe(context.noBackupFilesDir) },
            "performance diagnostics" to { PerformanceDiagnostics.clearStoredLog(context.filesDir) },
            "startup diagnostics" to { StartupDiagnostics.clear(context) },
            "notification emoji" to { clearNotificationEmojiArtwork(context) },
        )
    var allSucceeded = true
    steps.forEach { (area, cleanup) ->
        if (!attemptResidueCleanup(area) { cleanup() }) allSucceeded = false
    }
    return allSucceeded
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
): Boolean =
    runCatching(cleanup)
        .onFailure { appStateDebug { "$area cleanup failed: ${it.javaClass.simpleName}" } }
        .isSuccess
