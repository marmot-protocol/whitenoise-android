package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.translation.TRANSLATION_CHAT_KEY_PREFIX
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfiguration

/**
 * Which stored account keys belong to accounts that left the device. Every comparison is exact: a label never
 * matches another label it merely starts with.
 */
internal class AccountResidueMatch private constructor(
    private val labels: Set<String>,
    private val accountIds: Set<String>,
    private val departed: Boolean,
) {
    private val trimmedLabels by lazy { labels.mapTo(mutableSetOf(), String::trim) }
    private val labelTokens by lazy { labels.mapTo(mutableSetOf(), ::attachmentIdentityDigest) }

    /** A key holding the account label as given. */
    fun label(stored: String): Boolean = (stored in labels) == departed

    /** A key holding the trimmed account label, as the chat appearance, alert and read-aloud stores write it. */
    fun trimmedLabel(stored: String): Boolean = (stored in trimmedLabels) == departed

    /** A key holding the account's public key hex. */
    fun accountId(stored: String): Boolean = (stored in accountIds) == departed

    /** An attachment intent's account token, the digest of the label. */
    fun labelToken(stored: String): Boolean = (stored in labelTokens) == departed

    companion object {
        /** Sign Out & Wipe of one account. */
        fun departing(
            label: String,
            accountId: String?,
        ) = AccountResidueMatch(setOf(label), setOfNotNull(accountId?.takeIf(String::isNotBlank)), departed = true)

        /** Every account missing from an accepted native account list, signed-out accounts included as present. */
        fun absentFrom(accounts: List<AccountSummaryFfi>) =
            AccountResidueMatch(
                accounts.mapTo(mutableSetOf(), AccountSummaryFfi::label),
                accounts.mapTo(mutableSetOf(), AccountSummaryFfi::accountIdHex),
                departed = false,
            )
    }
}

/** One device-local store with entries keyed by account. */
internal class AccountResidueStore(
    val removeAccounts: (AccountResidueMatch) -> Unit,
)

/**
 * Every store keyed by account that has no cleanup of its own. Sign Out & Wipe clears the departing account here,
 * and each accepted account list drops accounts no longer on the device. Plain sign-out keeps these choices, like
 * chat mutes and alerts, because the account's history stays for signing back in.
 */
internal fun WhiteNoiseAppState.accountResidueStores(): List<AccountResidueStore> =
    listOf(
        AccountResidueStore { conversationVibrationPreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { ttsAutoReadPreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { ConversationWidgetConfiguration(appContext).removeAccounts(it::label) },
        AccountResidueStore { forgetAttachmentAccounts(appContext, it) },
        AccountResidueStore { localGroupDeleteCleanupJournal.removeAccounts(it::label) },
        appContext.lengthPrefixedAccountStore(TRANSLATION_PREFERENCES_NAME, TRANSLATION_CHAT_KEY_PREFIX),
        appContext.lengthPrefixedAccountStore(WAVE_DISMISSAL_PREFERENCES_NAME, keyPrefix = ""),
        AccountResidueStore { match -> preferences.removeKeys { key -> mainPreferenceAccountKey(key, match) } },
    )

/**
 * Main-preference key prefixes followed by an account and then a fixed number of `:` segments. Every other key in
 * the main preferences is device-wide, which AccountResidueCoverageTest enforces.
 */
internal val MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES: Map<String, Int> =
    mapOf(
        LongMessageCollapsePreferences.KEY_PREFIX to 1,
        ActionColorPreferences.PREFIX to 1,
        BubbleColorPreferences.CHAT_PREFIX to 2,
        BubbleColorPreferences.GLOBAL_PREFIX to 2,
    )

/** True when [key] is a main-preference entry of an account [match] accepts. */
internal fun mainPreferenceAccountKey(
    key: String,
    match: AccountResidueMatch,
): Boolean {
    val matrix = key.removePrefix(AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX)
    if (matrix != key) return matrix.substringBefore(':').let { it != MEDIA_MATRIX_DEFAULT_BUCKET && match.accountId(it) }
    return MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES.any { (prefix, segments) ->
        key.startsWith(prefix) && key.removePrefix(prefix).withoutSegments(segments)?.let(match::trimmedLabel) == true
    }
}

/** Legacy matrix bucket used before an account was bound; it is device-wide. */
private const val MEDIA_MATRIX_DEFAULT_BUCKET = "default"

private fun String.withoutSegments(count: Int): String? =
    (1..count).fold<Int, String?>(this) { rest, _ -> rest?.substringBeforeLast(':', "")?.takeIf(String::isNotEmpty) }

/** A store whose keys start `<keyPrefix><account length>:<account>:`. */
private fun Context.lengthPrefixedAccountStore(
    preferencesName: String,
    keyPrefix: String,
) = AccountResidueStore { match ->
    getSharedPreferences(preferencesName, Context.MODE_PRIVATE).removeKeys { key ->
        lengthPrefixedAccount(key, keyPrefix)?.let(match::label) == true
    }
}

private fun SharedPreferences.removeKeys(remove: (String) -> Boolean) {
    val removed = all.keys.filter(remove)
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
