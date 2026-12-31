package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NotificationActionRetryStore
import dev.ipf.whitenoise.android.notifications.NotificationReplyCompletionStore
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.translation.removeLegacyTranslationChoices
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfiguration
import kotlinx.coroutines.launch

/**
 * Which stored account keys belong to accounts that left the device. Every comparison is exact: a label never
 * matches another label it merely starts with.
 */
internal class AccountResidueMatch private constructor(
    private val labels: Set<String>,
    private val accountIds: Set<String>,
    /** True for Sign Out & Wipe, which may also drop records written before they carried an owner. */
    val departed: Boolean,
    /** Live label and normalized account ID pairs, for owner-bound records during retention. */
    private val owners: Set<Pair<String, String>> = emptySet(),
) {
    private val trimmedLabels by lazy { labels.mapTo(mutableSetOf(), String::trim) }
    private val lowercaseLabels by lazy {
        labels.mapTo(mutableSetOf()) { it.lowercase(java.util.Locale.ROOT) }
    }
    private val normalizedAccountIds by lazy {
        accountIds.mapTo(mutableSetOf()) { it.trim().lowercase(java.util.Locale.ROOT) }
    }
    private val labelTokens by lazy { labels.mapTo(mutableSetOf(), ::attachmentIdentityDigest) }
    private val trimmedLabelTokens by lazy { trimmedLabels.mapTo(mutableSetOf(), ::attachmentIdentityDigest) }

    /** True when this match represents an empty live account inventory during retention reconciliation. */
    val emptyInventory: Boolean get() = !departed && labels.isEmpty() && accountIds.isEmpty()

    /** A key holding the account label as given. */
    fun label(stored: String): Boolean = (stored in labels) == departed

    /** A key holding the trimmed account label, as the chat appearance, alert and read-aloud stores write it. */
    fun trimmedLabel(stored: String): Boolean = (stored in trimmedLabels) == departed

    /** A key holding the lowercase account label, as linked-device notices write it. */
    fun lowercaseLabel(stored: String): Boolean {
        val lowered = stored.lowercase(java.util.Locale.ROOT)
        return (lowered in lowercaseLabels) == departed
    }

    /** A key holding the account's trimmed lowercase public key hex. */
    fun accountId(stored: String): Boolean {
        val normalized = stored.trim().lowercase(java.util.Locale.ROOT)
        return (normalized in normalizedAccountIds) == departed
    }

    /**
     * A record bound to both the exact [label] and [accountId], as scoped settings store it. Wipe matches the label;
     * retention keeps only a live label and ID pair, so a reused label never inherits a departed account's values.
     */
    fun owner(
        label: String,
        accountId: String,
    ): Boolean =
        if (departed) {
            label in labels
        } else {
            (label to accountId.trim().lowercase(java.util.Locale.ROOT)) !in owners
        }

    /** An attachment intent's account token, the digest of the label. */
    fun labelToken(stored: String): Boolean = (stored in labelTokens) == departed

    /** The digest of the trimmed label, as contact picture records and directories name their owner. */
    fun trimmedLabelToken(stored: String): Boolean = (stored in trimmedLabelTokens) == departed

    companion object {
        /** Sign Out & Wipe of one account. */
        fun departing(
            label: String,
            accountId: String?,
        ) = AccountResidueMatch(setOf(label), setOfNotNull(accountId?.takeIf(String::isNotBlank)), departed = true)

        /** Every account missing from an accepted native account list, signed-out accounts included as present. */
        fun absentFrom(
            accounts: List<AccountSummaryFfi>,
            retained: List<AccountWipeCleanup> = emptyList(),
        ): AccountResidueMatch {
            val owners = accounts.mapTo(mutableSetOf()) { it.label to it.accountIdHex.trim().lowercase() }
            retained.mapNotNullTo(owners) { record ->
                val accountId = record.shareAccount ?: return@mapNotNullTo null
                record.account to accountId.trim().lowercase()
            }
            val labels = retained.mapTo(mutableSetOf(), AccountWipeCleanup::account)
            val accountIds = retained.mapNotNullTo(mutableSetOf(), AccountWipeCleanup::shareAccount)
            return AccountResidueMatch(
                accounts.mapTo(labels, AccountSummaryFfi::label),
                accounts.mapTo(accountIds, AccountSummaryFfi::accountIdHex),
                departed = false,
                owners = owners,
            )
        }
    }
}

/** One device-local store with entries keyed by account. */
internal class AccountResidueStore(
    val removeAccounts: (AccountResidueMatch) -> Unit,
    val removeAccountsIfCurrent: ((AccountResidueMatch, () -> Boolean) -> Unit)?,
) {
    /** Creates a residue store whose cleanup runs inside the account-list lifetime guard. */
    constructor(removeAccounts: (AccountResidueMatch) -> Unit) : this(removeAccounts, null)
}

/**
 * Every store keyed by account that has no cleanup of its own. Sign Out & Wipe clears the departing account here,
 * and each accepted account list drops accounts no longer on the device. Plain sign-out keeps these choices, like
 * chat mutes and alerts, because the account's history stays for signing back in. Only Sign Out & Wipe clears
 * markers guarding a destructive action (such as `wipe_when_unlinked_kept_accounts`); list-absence reconciliation
 * never removes them, because a transient omission must not arm an automatic wipe.
 */
internal fun WhiteNoiseAppState.accountResidueStores(): List<AccountResidueStore> =
    listOf(
        AccountResidueStore(
            removeAccounts = { attachmentRemovalJournal.removeAccounts(it) },
            removeAccountsIfCurrent = { match, isCurrent -> attachmentRemovalJournal.removeAccounts(match, isCurrent) },
        ),
        AccountResidueStore { chatFolderPreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { chatMutePreferences.removeAccounts(remove = it::trimmedLabel) },
        AccountResidueStore { defaultDisappearingMessagesPreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { legacyDraftMigrationSource.removeAccounts(it) },
        AccountResidueStore { conversationVibrationPreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { match ->
            if (!match.departed) ttsAutoReadPreferences.removeAccounts(match::trimmedLabel)
        },
        AccountResidueStore { DeviceLinkOffers.shared(appContext).removeAccounts(it::accountId) },
        AccountResidueStore { LinkedDeviceNotices.shared(appContext).removeAccounts(it::lowercaseLabel) },
        AccountResidueStore { deviceLinkRequests.removeAccounts(it) },
        AccountResidueStore { signInAlerts.removeAccounts(it) },
        AccountResidueStore { notificationProfiles.removeAccounts(it) },
        AccountResidueStore { BackgroundConnectionPreferences.removeAccounts(appContext, it::label) },
        AccountResidueStore { memberMutePreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { lookalikeDismissalPreferences.removeAccounts(it::trimmedLabel) },
        AccountResidueStore { removeHiddenMessagesForAccounts(it) },
        AccountResidueStore { knownAgentAccountsStore.removeAccounts(it) },
        AccountResidueStore { myAgentsStore.removeAccounts(it) },
        AccountResidueStore { runtimeMirrors.agentHistoryScans.removeAccounts(it::label) },
        AccountResidueStore { removeRemoteSignerAccounts(it) },
        // Native wipe already succeeded on this path. Retention uses its separate account evidence check.
        AccountResidueStore { match ->
            if (match.departed) contactPictureStore.removeAccounts(match)
        },
        AccountResidueStore { ConversationWidgetConfiguration(appContext).removeAccounts(it::label) },
        AccountResidueStore { forgetAttachmentAccounts(appContext, it) },
        AccountResidueStore { match ->
            check(AutomaticAttachmentNetworkWaits.get(appContext).forgetAccounts(match::label)) { "waits not saved" }
        },
        // Owner-tagged records, so a finished action WorkManager already pruned still leaves with its account.
        AccountResidueStore { NotificationActionRetryStore.create(appContext).removeAccounts(it) },
        AccountResidueStore { NotificationReplyCompletionStore.create(appContext).removeAccounts(it) },
        AccountResidueStore { NotificationTapTokens.create(appContext).removeAccounts(it) },
        // A departed account can never replay its pending local delete intents.
        AccountResidueStore { match ->
            localGroupDeleteCleanupJournal.run { pending().filter { match.label(it.account) }.forEach(::finish) }
        },
        appContext.lengthPrefixedAccountStore(WAVE_DISMISSAL_PREFERENCES_NAME, keyPrefix = ""),
        AccountResidueStore { match ->
            Nip55.removeAccountBindings(
                appContext,
                removeAccount = match::accountId,
                clearLegacy = match.emptyInventory || (match.departed && accounts.none { !match.label(it.label) }),
            )
        },
        AccountResidueStore { match ->
            preferences.removeKeys { key -> mainPreferenceAccountKey(key, match) && !isScopedLegacyKey(key) }
        },
        // Scoped settings suspend on the shared commit lock, so they run after these stores; see removeScopedSettings.
    )

/**
 * Removes the scoped values and legacy keys of every owner [match] accepts. The separate translation file must be
 * cleared before its canonical values and import markers. Retention supplies [current] to both commits.
 */
internal suspend fun WhiteNoiseAppState.removeScopedSettings(
    match: AccountResidueMatch,
    current: () -> Boolean = { true },
): Result<Unit> {
    val translation = removeLegacyTranslationChoices(match, current)
    if (translation.isFailure) return translation
    return scopedSettings.removeOwners(
        match = match,
        migrations = SCOPED_SETTINGS_MIGRATIONS.values,
        current = current,
        currentOwners = { scopedSettingOwners() },
    )
}

/**
 * Main-preference key prefixes followed by an account and then a fixed number of `:` segments. Every other key in
 * the main preferences is device-wide, which AccountResidueCoverageTest enforces.
 */
internal val MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES: Map<String, Int> =
    mapOf(
        LongMessageCollapsePreferences.KEY_PREFIX to 1,
        WideGroupMessagesPreferences.CHAT_KEY_PREFIX to 1,
        AgentMessageTargetPreferences.CHAT_KEY_PREFIX to 1,
        ActionColorPreferences.PREFIX to 1,
        ATTACHMENT_POLICY_ENFORCED_KEY_PREFIX to 1,
        LegacyBubbleColors.CHAT_PREFIX to 2,
        LegacyBubbleColors.GLOBAL_PREFIX to 2,
    )

/** True when [key] is a main-preference entry of an account [match] accepts. */
internal fun mainPreferenceAccountKey(
    key: String,
    match: AccountResidueMatch,
): Boolean {
    val matrix = key.removePrefix(AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX)
    val disappearingAccount = DefaultDisappearingMessagesPreferences.accountFromKey(key)
    return when {
        matrix != key -> {
            val bucket = matrix.substringBefore(':')
            bucket != MEDIA_MATRIX_DEFAULT_BUCKET && match.accountId(bucket)
        }
        disappearingAccount != null -> match.trimmedLabel(disappearingAccount)
        else ->
            MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES.any { (prefix, segments) ->
                key.startsWith(prefix) &&
                    key.removePrefix(prefix).withoutSegments(segments)?.let(match::trimmedLabel) == true
            }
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
    val lengthEnd = if (key.startsWith(keyPrefix)) key.indexOf(':', keyPrefix.length) else -1
    val length =
        key
            .takeIf { lengthEnd > keyPrefix.length }
            ?.substring(keyPrefix.length, lengthEnd)
            ?.takeIf { it.all(Char::isDigit) }
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
    val accountEnd = length?.let { lengthEnd + 1 + it }
    return accountEnd
        ?.takeIf { it in 0 until key.length && key[it] == ':' }
        ?.let { key.substring(lengthEnd + 1, it) }
}

/** Warms and migrates every Keystore-backed local store and legacy private file off Main at startup. */
internal fun WhiteNoiseAppState.warmEncryptedLocalStores(accountRefs: Collection<String>) {
    // Start member-mute loading immediately on its own IO worker ahead of heavier startup sweeps.
    memberMutePreferences
    contactPictureStore.cleanOrphans()
    chatFolderPreferences.warm(accountRefs)
    notificationProfiles
    hiddenMessagesStore.warm()
    mutationsScope.launch { voiceNotes.migrateLegacyDrafts() }
}
