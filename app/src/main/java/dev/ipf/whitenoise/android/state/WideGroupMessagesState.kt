package dev.ipf.whitenoise.android.state

/** The device default for omitting sender photos beside incoming group messages, and whether it was chosen. */
internal fun WhiteNoiseAppState.wideGroupMessagesForDevice(): ResolvedSetting<Boolean> {
    val device = SettingScope.Device
    return resolveSetting(WIDE_GROUP_MESSAGES_SETTING, device)
}

/** Saves the device default that accounts and chats without their own choice follow. */
internal fun WhiteNoiseAppState.updateWideGroupMessagesDeviceDefault(enabled: Boolean) {
    updateSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device, enabled)
}

/** [accountRef]'s default for its chats, or null before that account loads. */
internal fun WhiteNoiseAppState.wideGroupMessagesForAccount(accountRef: String?): ResolvedSetting<Boolean>? {
    val owner = settingOwner(accountRef) ?: return null
    return resolveSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(owner))
}

/** Saves [accountRef]'s default; null follows the device again. */
internal fun WhiteNoiseAppState.updateWideGroupMessagesForAccount(
    enabled: Boolean?,
    accountRef: String? = activeAccountRef,
) {
    val owner = settingOwner(accountRef) ?: return
    updateSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Account(owner), enabled)
}

/** The setting for [groupIdHex] of [accountRef]; before that account loads, only the device value applies. */
internal fun WhiteNoiseAppState.wideGroupMessagesForChat(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): ResolvedSetting<Boolean> {
    val scope = settingOwner(accountRef)?.let { SettingScope.Chat(it, groupIdHex) } ?: SettingScope.Device
    return resolveSetting(WIDE_GROUP_MESSAGES_SETTING, scope)
}

/** Saves the choice for [groupIdHex] of [accountRef]; null follows the account again. */
internal fun WhiteNoiseAppState.updateWideGroupMessagesInGroup(
    groupIdHex: String,
    enabled: Boolean?,
    accountRef: String? = activeAccountRef,
) {
    val owner = settingOwner(accountRef) ?: return
    updateSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Chat(owner, groupIdHex), enabled)
}

/** Whether incoming messages in [groupIdHex] use the wide group layout for [accountRef]. */
internal fun WhiteNoiseAppState.wideGroupMessagesInGroup(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): Boolean = wideGroupMessagesForChat(groupIdHex, accountRef).value
