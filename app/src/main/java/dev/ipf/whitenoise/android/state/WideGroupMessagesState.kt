package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R

/** Wide group messages in the shared scoped-settings UI: On/Off at the account and per group chat. */
internal val WIDE_GROUP_MESSAGES =
    ScopedSettingSpec(
        key = WIDE_GROUP_MESSAGES_SETTING,
        title = R.string.wide_group_messages,
        icon = R.drawable.ic_forum,
        options = ON_OFF_OPTIONS,
        description = R.string.wide_group_messages_subtitle,
        explanation = R.string.wide_group_messages_explanation,
        aliases = R.string.settings_search_alias_wide_group_messages,
        migration = WideGroupMessagesPreferences.migration,
        groupsOnly = true,
    )

/** The device default for omitting sender photos beside incoming group messages, and whether it was chosen. */
internal fun WhiteNoiseAppState.wideGroupMessagesForDevice() = settingForDevice(WIDE_GROUP_MESSAGES_SETTING)

/** Saves the device default that accounts and chats without their own choice follow. */
internal fun WhiteNoiseAppState.updateWideGroupMessagesDeviceDefault(enabled: Boolean) {
    updateSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device, enabled)
}

/** [accountRef]'s default for its chats, or null before that account loads. */
internal fun WhiteNoiseAppState.wideGroupMessagesForAccount(accountRef: String?): ResolvedSetting<Boolean>? =
    settingForAccount(WIDE_GROUP_MESSAGES_SETTING, accountRef)

/** The setting for [groupIdHex] of [accountRef]; before that account loads, only the device value applies. */
internal fun WhiteNoiseAppState.wideGroupMessagesForChat(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): ResolvedSetting<Boolean> = settingForChat(WIDE_GROUP_MESSAGES_SETTING, groupIdHex, accountRef)

/** Whether incoming messages in [groupIdHex] use the wide group layout for [accountRef]. */
internal fun WhiteNoiseAppState.wideGroupMessagesInGroup(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): Boolean = wideGroupMessagesForChat(groupIdHex, accountRef).value
