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

    private val chats = LegacyChatBooleans(CHAT_KEY_PREFIX, WIDE_GROUP_MESSAGES_SETTING)

    /** Imports the device default and each account's chat choices, retiring each legacy key in the import commit. */
    val migration =
        ScopedSettingsMigration(
            markerId = "migration.wide_group_messages",
            device = { raw -> importDevice(raw) },
            owner = chats::import,
            chatKeys = chats::keys,
            legacyAccountLabel = chats::accountLabel,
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

    /** Groups with a pending legacy wide-group choice for [accountRef], so a group upgrade can move it. */
    fun chatGroupIds(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Set<String> = chats.groupIds(preferences, accountRef)
}
