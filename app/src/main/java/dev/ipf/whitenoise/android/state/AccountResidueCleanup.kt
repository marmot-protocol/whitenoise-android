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

private const val LAST_ACCOUNT_DEVICE_RESIDUE_PENDING_KEY = "last_account_device_residue_pending"
private const val DEVICE_RESIDUE_FAILURE_REASON =
    "Some local diagnostics or notification cache files could not be removed"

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
    ImageSearchCache.shared.clear()
    attemptResidueCleanup("clipboard") { clearOwnedSensitiveClipboard(appContext) }
    val editorCleanup = purgeWipedAccountSources(wipedRef, wipedShareAccount)
    val departing = AccountResidueMatch.departing(wipedRef, wipedShareAccount)
    val wipingLastAccount = accounts.none { !departing.label(it.label) }
    var deviceResidueFailure: WipeFailureItem? = null
    withContext(NonCancellable + Dispatchers.IO) {
        markLastAccountDeviceResiduePending()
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
                preferences.edit().remove(LAST_ACCOUNT_DEVICE_RESIDUE_PENDING_KEY).commit()
            } else {
                deviceResidueFailure = WipeFailureItem(subject = null, reason = DEVICE_RESIDUE_FAILURE_REASON)
            }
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
        attemptResidueCleanup("last-account device residue retention") {
            reconcilePendingLastAccountDeviceResidue(accounts) { accountListLifetime.isCurrent(accountListToken) }
        }
    }
}

/** Records a durable retry marker so process death or stale account lists never skip last-account device cleanup. */
internal fun WhiteNoiseAppState.markLastAccountDeviceResiduePending() {
    runCatching { preferences.edit().putBoolean(LAST_ACCOUNT_DEVICE_RESIDUE_PENDING_KEY, true).commit() }
}

/**
 * Reconciles a pending last-account device-residue wipe against a confirmed native account inventory.
 * Clears the marker when accounts remain; when the confirmed inventory is empty and still current, runs
 * [clearLastAccountDeviceResidue] and clears the marker only if every store succeeds (#5398).
 */
internal fun WhiteNoiseAppState.reconcilePendingLastAccountDeviceResidue(
    confirmedAccounts: List<AccountSummaryFfi>,
    isCurrent: () -> Boolean,
): Boolean =
    when {
        !preferences.getBoolean(LAST_ACCOUNT_DEVICE_RESIDUE_PENDING_KEY, false) -> true
        !isCurrent() -> false
        confirmedAccounts.isNotEmpty() -> {
            preferences.edit().remove(LAST_ACCOUNT_DEVICE_RESIDUE_PENDING_KEY).commit()
            true
        }
        else -> {
            val cleared = clearLastAccountDeviceResidue(appContext)
            if (cleared && isCurrent()) {
                preferences.edit().remove(LAST_ACCOUNT_DEVICE_RESIDUE_PENDING_KEY).commit()
            }
            cleared
        }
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
