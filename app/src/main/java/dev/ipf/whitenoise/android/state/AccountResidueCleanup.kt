package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.cancelAccountNotificationActions
import dev.ipf.whitenoise.android.notifications.groupChannelShortcutIds
import dev.ipf.whitenoise.android.translation.TRANSLATION_CHAT_KEY_PREFIX
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One device-local store whose entries are keyed by account label. */
internal class AccountResidueStore(
    val clearAccount: (String) -> Unit,
    val retainAccounts: (Set<String>) -> Unit,
)

/**
 * Every per-chat choice store keyed by account label that has no cleanup of its own. Sign Out & Wipe clears the
 * departing account here, and each accepted account list drops accounts no longer on the device. Plain sign-out keeps
 * these choices, like chat mutes and alerts, because the account's history stays for signing back in.
 */
internal fun WhiteNoiseAppState.accountResidueStores(): List<AccountResidueStore> =
    listOf(
        AccountResidueStore(
            clearAccount = conversationVibrationPreferences::clearAccount,
            retainAccounts = conversationVibrationPreferences::retainAccounts,
        ),
        appContext.lengthPrefixedAccountStore(TRANSLATION_PREFERENCES_NAME, TRANSLATION_CHAT_KEY_PREFIX),
        appContext.lengthPrefixedAccountStore(WAVE_DISMISSAL_PREFERENCES_NAME, keyPrefix = ""),
    )

/** Plain sign-out: stops the account's queued notification actions and retires session media. */
internal suspend fun WhiteNoiseAppState.clearSignedOutAccountResidue(accountRef: String) {
    cancelNotificationActionsFor(accountRef)
    wipeSignedOutMedia(accountRef)
}

/**
 * Sign Out & Wipe: after the account's notification channels are deleted, drops its per-chat choices, notification
 * routing, queued notification actions and staged diagnostic exports. One failing store never stops the others.
 */
internal suspend fun WhiteNoiseAppState.clearWipedAccountResidue(
    wipedRef: String,
    wipedShareAccount: String?,
    knownGroupIds: Set<String>,
) {
    purgeWipedAccountSources(wipedRef, wipedShareAccount)
    withContext(NonCancellable + Dispatchers.IO) {
        attemptResidueCleanup("notification routing") {
            val groupIds = knownGroupIds + conversationVibrationPreferences.groupIdsForAccount(wipedRef)
            conversationNotificationRouting.forgetShortcuts(groupChannelShortcutIds(wipedRef, groupIds))
        }
        accountResidueStores().forEach { store ->
            attemptResidueCleanup("account choice") { store.clearAccount(wipedRef) }
        }
        attemptResidueCleanup("diagnostic export") { clearPreparedAuditLogShares(appContext.cacheDir) }
    }
    cancelNotificationActionsFor(wipedRef)
}

/** Replays per-account cleanup for a successful, still-current native inventory, keeping signed-out accounts. */
internal fun WhiteNoiseAppState.scheduleAccountResidueReconciliation(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    scheduleDisplayAvatarAccountReconciliation(accounts, accountListToken)
    val present = accounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
    mutationsScope.launch(Dispatchers.IO) {
        accountResidueStores().forEach { store ->
            attemptResidueCleanup("account choice retention") {
                accountListLifetime.runIfCurrent(accountListToken) { store.retainAccounts(present) }
            }
        }
    }
}

private suspend fun WhiteNoiseAppState.cancelNotificationActionsFor(accountRef: String) {
    withContext(NonCancellable + Dispatchers.IO) {
        attemptResidueCleanup("notification action") { cancelAccountNotificationActions(appContext, accountRef) }
    }
}

/** Failures stay identifier-free and never interrupt sign-out; account retention retries on the next list. */
private inline fun attemptResidueCleanup(
    area: String,
    cleanup: () -> Unit,
) {
    runCatching(cleanup).onFailure { appStateDebug { "$area cleanup failed: ${it.javaClass.simpleName}" } }
}

/** A store whose keys start `<keyPrefix><account length>:<account>:`. */
private fun Context.lengthPrefixedAccountStore(
    preferencesName: String,
    keyPrefix: String,
): AccountResidueStore {
    val preferences = { getSharedPreferences(preferencesName, Context.MODE_PRIVATE) }
    return AccountResidueStore(
        clearAccount = { account -> preferences().removeAccountKeys(keyPrefix) { it == account } },
        retainAccounts = { accounts -> preferences().removeAccountKeys(keyPrefix) { it !in accounts } },
    )
}

private fun SharedPreferences.removeAccountKeys(
    keyPrefix: String,
    removeAccount: (String) -> Boolean,
) {
    val removed = all.keys.filter { key -> lengthPrefixedAccount(key, keyPrefix)?.let(removeAccount) == true }
    if (removed.isEmpty()) return
    val editor = edit()
    removed.forEach(editor::remove)
    check(editor.commit()) { "account choice cleanup not saved" }
}

/** Reads the account from a `<keyPrefix><length>:<account>:...` key, or null when [key] has another shape. */
internal fun lengthPrefixedAccount(
    key: String,
    keyPrefix: String,
): String? {
    if (!key.startsWith(keyPrefix)) return null
    val lengthEnd = key.indexOf(':', keyPrefix.length)
    val digits = if (lengthEnd > keyPrefix.length) key.substring(keyPrefix.length, lengthEnd) else return null
    val length = digits.takeIf { it.all(Char::isDigit) }?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val accountEnd = lengthEnd + 1 + length
    if (accountEnd >= key.length || accountEnd < 0 || key[accountEnd] != ':') return null
    return key.substring(lengthEnd + 1, accountEnd)
}
