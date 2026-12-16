package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R

/** Collapse long messages in the shared scoped-settings UI: On/Off at the device, the account and per chat. */
internal val LONG_MESSAGE_COLLAPSE =
    ScopedSettingSpec(
        key = LONG_MESSAGE_COLLAPSE_SETTING,
        title = R.string.collapse_long_messages,
        icon = R.drawable.ic_wrap_text,
        options = ON_OFF_OPTIONS,
        description = R.string.collapse_long_messages_subtitle,
        aliases = R.string.settings_search_alias_collapse_long_messages,
        migration = LongMessageCollapsePreferences.migration,
    )

/** The setting for [groupIdHex] of [accountRef]; before that account loads, only the device value applies. */
internal fun WhiteNoiseAppState.longMessageCollapseForChat(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): ResolvedSetting<Boolean> = settingForChat(LONG_MESSAGE_COLLAPSE_SETTING, groupIdHex, accountRef)

/** Whether long messages in [groupIdHex] open collapsed for [accountRef]. */
internal fun WhiteNoiseAppState.collapseLongMessagesInGroup(
    groupIdHex: String,
    accountRef: String? = activeAccountRef,
): Boolean = longMessageCollapseForChat(groupIdHex, accountRef).value
