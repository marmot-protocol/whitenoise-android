package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/**
 * Whether long messages open as a preview with Read more. A chat inherits its account's value, which inherits the
 * device's; the factory default collapses them. Each message's own Read more or Show less stays separate.
 */
internal val LONG_MESSAGE_COLLAPSE_SETTING =
    SettingKey(
        id = "collapse_long_messages",
        codec = BooleanSettingCodec,
        default = { true },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/**
 * The legacy long-message keys in the main SharedPreferences file, read only to import them into
 * [LONG_MESSAGE_COLLAPSE_SETTING]. Only chats had a
 * choice, stored as `<prefix><trimmedAccount>:<lowercaseGroupId>`. Turning collapse back On removed the key, so a
 * stored value is an explicit Off and a missing one follows the default.
 */
internal object LongMessageCollapsePreferences {
    internal const val KEY_PREFIX = "collapse_long_messages:"

    private val chats = LegacyChatBooleans(KEY_PREFIX, LONG_MESSAGE_COLLAPSE_SETTING)

    /** Imports each account's chat choices, retiring each legacy key in the import commit. */
    val migration =
        ScopedSettingsMigration(
            markerId = "migration.collapse_long_messages",
            device = { LegacyImport() },
            owner = chats::import,
            chatKeys = chats::keys,
            legacyAccountLabel = chats::accountLabel,
            legacyLevels = setOf(SettingLevel.Chat),
        )

    /** Groups with a pending legacy long-message choice for [accountRef], so a group upgrade can move it. */
    fun chatGroupIds(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Set<String> = chats.groupIds(preferences, accountRef)
}
