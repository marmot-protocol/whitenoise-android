package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/**
 * Whether incoming group messages omit sender photos for wider bubbles. A chat inherits its account's value, which
 * inherits the device's; the factory default keeps sender photos.
 */
internal val WIDE_GROUP_MESSAGES_SETTING =
    SettingKey(
        id = "wide_group_messages",
        codec = BooleanSettingCodec,
        default = { false },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/**
 * The legacy wide-group-messages keys in the main SharedPreferences file, read only to import them into
 * [WIDE_GROUP_MESSAGES_SETTING]. The device default was `wide_group_messages_global`; chat choices were
 * `<prefix><trimmedAccount>:<lowercaseGroupId>` booleans, where a stored false was an explicit Off.
 */
internal object WideGroupMessagesPreferences {
    internal const val KEY_GLOBAL_DEFAULT = "wide_group_messages_global"
    internal const val CHAT_KEY_PREFIX = "wide_group_messages_chat:"

    /**
     * Imports the device default and each account's chat choices, retiring each legacy key in the import commit. Every
     * account whose label trims to a chat key's label read that key, so each of them keeps its value. A non-boolean
     * value stays for residue cleanup.
     */
    val migration =
        ScopedSettingsMigration(
            markerId = "migration.wide_group_messages",
            device = { raw -> importDevice(raw) },
            owner = { raw, owner, owners -> importChats(raw, owner, owners) },
            chatKeys = { label, groupIdHex -> legacyChatKeys(label, groupIdHex) },
            legacyAccountLabel = ::legacyChatAccount,
            legacyLevels = setOf(SettingLevel.Device, SettingLevel.Chat),
        )

    /** The device default as its scoped value, retiring the legacy global key. */
    private fun importDevice(raw: Map<String, *>): LegacyImport {
        val value = raw[KEY_GLOBAL_DEFAULT] as? Boolean ?: return LegacyImport()
        val key = ScopedPreferenceKey.encode(SettingScope.Device, WIDE_GROUP_MESSAGES_SETTING.id)
        return LegacyImport(
            values = key?.let { mapOf(it to BooleanSettingCodec.encode(value)) }.orEmpty(),
            retire = setOf(KEY_GLOBAL_DEFAULT),
        )
    }

    /** [owner]'s legacy chat choices, imported for every owner in [owners] whose trimmed label read the same keys. */
    private fun importChats(
        raw: Map<String, *>,
        owner: SettingOwner,
        owners: List<SettingOwner>,
    ): LegacyImport {
        val account = owner.label.trim()
        val claimants = (owners + owner).filter { it.label.trim() == account }.distinct()
        val values = mutableMapOf<String, String>()
        val retire = mutableSetOf<String>()
        raw.forEach { (legacy, value) ->
            val group = legacyChatGroup(legacy, account)
            val keys = group?.let { claimants.mapNotNull { chatKey(SettingScope.Chat(it, group)) } }.orEmpty()
            if (keys.isNotEmpty() && value is Boolean) {
                keys.forEach { values[it] = BooleanSettingCodec.encode(value) }
                retire += legacy
            }
        }
        return LegacyImport(values, retire)
    }

    /** The scoped key of the chat-level value at [scope], or null when the scope cannot be stored. */
    private fun chatKey(scope: SettingScope.Chat): String? {
        val id = WIDE_GROUP_MESSAGES_SETTING.id
        return ScopedPreferenceKey.encode(scope, id)
    }

    /** The legacy key that held chat [groupIdHex]'s choice under account [label]. */
    private fun legacyChatKeys(
        label: String,
        groupIdHex: String,
    ): Set<String> = normalizedLowerHex(groupIdHex)?.let { setOf("$CHAT_KEY_PREFIX${label.trim()}:$it") }.orEmpty()

    /** The group of a legacy chat key written for trimmed label [account], or null for any other key. */
    private fun legacyChatGroup(
        legacy: String,
        account: String,
    ): String? = legacy.takeIf { legacyChatAccount(it) == account }?.substringAfterLast(':')

    /** Extracts the historical trimmed label from a legacy chat key. */
    private fun legacyChatAccount(legacy: String): String? =
        legacy
            .takeIf { it.startsWith(CHAT_KEY_PREFIX) }
            ?.removePrefix(CHAT_KEY_PREFIX)
            ?.substringBeforeLast(':', "")
            ?.takeIf(String::isNotEmpty)

    /** Returns normalized group IDs with an explicit override stored for [accountRef]. */
    fun chatGroupIds(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Set<String> {
        val account = LongMessageCollapsePreferences.normalizedAccountRef(accountRef) ?: return emptySet()
        val prefix = "$CHAT_KEY_PREFIX$account:"
        return preferences.all.keys
            .filter { it.startsWith(prefix) }
            .mapNotNullTo(mutableSetOf()) { LongMessageCollapsePreferences.normalizedGroupId(it.removePrefix(prefix)) }
    }
}
