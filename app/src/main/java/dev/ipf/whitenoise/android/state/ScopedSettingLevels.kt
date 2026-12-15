package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.SettingScope.Device

/** [key] at the device, which accounts and chats without their own value follow. */
internal fun <T : Any> WhiteNoiseAppState.settingForDevice(key: SettingKey<T>) = resolveSetting(key, Device)

/** [accountRef]'s default of [key] for its chats, or null before that account loads. */
internal fun <T : Any> WhiteNoiseAppState.settingForAccount(
    key: SettingKey<T>,
    accountRef: String?,
): ResolvedSetting<T>? {
    val owner = settingOwner(accountRef) ?: return null
    return resolveSetting(key, SettingScope.Account(owner))
}

/** [key] in chat [groupIdHex] of [accountRef]; before that account loads, only the device value applies. */
internal fun <T : Any> WhiteNoiseAppState.settingForChat(
    key: SettingKey<T>,
    groupIdHex: String,
    accountRef: String?,
): ResolvedSetting<T> {
    val scope = settingOwner(accountRef)?.let { SettingScope.Chat(it, groupIdHex) } ?: Device
    return resolveSetting(key, scope)
}

/** What a chat's Default follows: [accountRef]'s value, or the device's before that account loads. */
internal fun <T : Any> WhiteNoiseAppState.settingChatParent(
    key: SettingKey<T>,
    accountRef: String?,
): ResolvedSetting<T> = settingForAccount(key, accountRef) ?: settingForDevice(key)

/** Saves [accountRef]'s default of [key]; null follows the device again. Does nothing before that account loads. */
internal fun <T : Any> WhiteNoiseAppState.updateSettingForAccount(
    key: SettingKey<T>,
    value: T?,
    accountRef: String?,
) {
    val owner = settingOwner(accountRef) ?: return
    updateSetting(key, SettingScope.Account(owner), value)
}

/** Saves [key] for chat [groupIdHex] of [accountRef]; null follows the account again. */
internal fun <T : Any> WhiteNoiseAppState.updateSettingInChat(
    key: SettingKey<T>,
    groupIdHex: String,
    value: T?,
    accountRef: String?,
) {
    val owner = settingOwner(accountRef) ?: return
    updateSetting(key, SettingScope.Chat(owner, groupIdHex), value)
}
