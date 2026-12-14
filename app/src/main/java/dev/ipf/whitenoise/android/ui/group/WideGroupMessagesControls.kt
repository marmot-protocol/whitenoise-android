@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesInGroup
import dev.ipf.whitenoise.android.state.wideGroupMessagesForAccount
import dev.ipf.whitenoise.android.state.wideGroupMessagesForChat
import dev.ipf.whitenoise.android.state.wideGroupMessagesForDevice
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink

internal const val WIDE_GROUP_MESSAGES_CHAT_ROW_TAG = "chat_info.wide_group_messages"

/** Default/On/Off selection at one account or chat; Default stores nothing so the level inherits. */
internal enum class WideGroupMessagesChoice(
    val value: Boolean?,
) {
    Default(null),
    On(true),
    Off(false),
}

/** The picker choice for an explicit stored value, or Default when the level inherits. */
internal fun wideGroupMessagesChoiceFor(explicit: Boolean?): WideGroupMessagesChoice {
    val choices = WideGroupMessagesChoice.entries
    return choices.first { it.value == explicit }
}

/** The label for [explicit] at one level, naming the [inherited] value on Default. */
@StringRes
internal fun wideGroupMessagesLabelRes(
    explicit: Boolean?,
    inherited: Boolean,
): Int =
    when (explicit) {
        null ->
            if (inherited) R.string.wide_group_messages_use_default_on else R.string.wide_group_messages_use_default_off
        true -> R.string.wide_group_messages_on
        false -> R.string.wide_group_messages_off
    }

/** The row summary of a resolved level: its own choice, or Default with the value it inherits. */
@StringRes
internal fun wideGroupMessagesSummaryRes(resolved: ResolvedSetting<Boolean>): Int {
    val explicit = resolved.explicitValue
    return wideGroupMessagesLabelRes(explicit, resolved.value)
}

/** The chat row summary: its own choice, or Default with the value it inherits and where that comes from. */
@Composable
internal fun wideGroupMessagesChatSummary(resolved: ResolvedSetting<Boolean>): String {
    val summary = stringResource(wideGroupMessagesSummaryRes(resolved))
    if (resolved.explicitValue != null) return summary
    return stringResource(R.string.setting_value_with_source, summary, stringResource(inheritedSourceRes(resolved)))
}

/** Where a level's Default comes from, given its [parent]'s resolved value. */
@StringRes
internal fun inheritedSourceRes(parent: ResolvedSetting<*>): Int =
    if (parent.source == SettingSource.Account) R.string.setting_source_account else R.string.setting_source_device

/** Adds the per-group Wide group messages row inside Chat settings. */
internal fun SettingsGroupScope.wideGroupMessagesRow(
    value: String,
    onOpen: () -> Unit,
) {
    row("wide_group_messages") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.wide_group_messages),
            value = value,
            explanation = stringResource(R.string.wide_group_messages_explanation),
            onClick = onOpen,
            modifier = Modifier.testTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG),
            leading = { SettingsLeadingIcon(R.drawable.ic_forum) },
        )
    }
}

/** Default/On/Off picker for one level whose Default inherits [parent], naming where that value comes from. */
@Composable
internal fun WideGroupMessagesChoiceDialog(
    explicit: Boolean?,
    parent: ResolvedSetting<Boolean>,
    onDismiss: () -> Unit,
    onSelect: (Boolean?) -> Unit,
) {
    val labels =
        WideGroupMessagesChoice.entries.associateWith {
            stringResource(wideGroupMessagesLabelRes(it.value, parent.value))
        }
    val source = stringResource(inheritedSourceRes(parent))
    ChoiceDialog(
        title = stringResource(R.string.wide_group_messages),
        values = WideGroupMessagesChoice.entries,
        selected = wideGroupMessagesChoiceFor(explicit),
        label = labels::getValue,
        supportingText = stringResource(R.string.wide_group_messages_subtitle),
        subtitle = { if (it == WideGroupMessagesChoice.Default) source else null },
        onDismiss = onDismiss,
        onSelect = { choice ->
            onDismiss()
            onSelect(choice.value)
        },
    )
}

/** Per-chat picker; its Default follows the chat's account, or the device before that account loads. */
@Composable
internal fun WideGroupMessagesPickerDialog(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    onDismiss: () -> Unit,
) {
    val groupIdHex = controller.group.groupIdHex
    val accountRef = controller.boundAccountRef
    WideGroupMessagesChoiceDialog(
        explicit = appState.wideGroupMessagesForChat(groupIdHex, accountRef).explicitValue,
        parent = appState.wideGroupMessagesForAccount(accountRef) ?: appState.wideGroupMessagesForDevice(),
        onDismiss = onDismiss,
        onSelect = { appState.updateWideGroupMessagesInGroup(groupIdHex, it, accountRef) },
    )
}
