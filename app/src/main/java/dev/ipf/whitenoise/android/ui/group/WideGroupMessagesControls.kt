@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WideGroupMessagesOverride
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink

internal const val WIDE_GROUP_MESSAGES_CHAT_ROW_TAG = "chat_info.wide_group_messages"

/** Returns the localized summary label for a group's wide-messages choice. */
@StringRes
internal fun wideGroupMessagesLabelRes(
    override: WideGroupMessagesOverride?,
    globalDefaultEnabled: Boolean,
): Int =
    when (override) {
        null ->
            if (globalDefaultEnabled) {
                R.string.wide_group_messages_use_default_on
            } else {
                R.string.wide_group_messages_use_default_off
            }
        WideGroupMessagesOverride.ON -> R.string.wide_group_messages_on
        WideGroupMessagesOverride.OFF -> R.string.wide_group_messages_off
    }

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

private enum class WideGroupMessagesChoice(
    val override: WideGroupMessagesOverride?,
) {
    Default(null),
    On(WideGroupMessagesOverride.ON),
    Off(WideGroupMessagesOverride.OFF),
}

/** Three-way per-group picker: follow the global default, force On, or force Off. */
@Composable
internal fun WideGroupMessagesPickerDialog(
    globalDefaultEnabled: Boolean,
    selectedOverride: WideGroupMessagesOverride?,
    onDismiss: () -> Unit,
    onSelect: (WideGroupMessagesOverride?) -> Unit,
) {
    val selected =
        when (selectedOverride) {
            null -> WideGroupMessagesChoice.Default
            WideGroupMessagesOverride.ON -> WideGroupMessagesChoice.On
            WideGroupMessagesOverride.OFF -> WideGroupMessagesChoice.Off
        }
    val labels =
        WideGroupMessagesChoice.entries.associateWith { choice ->
            stringResource(wideGroupMessagesLabelRes(choice.override, globalDefaultEnabled))
        }
    ChoiceDialog(
        title = stringResource(R.string.wide_group_messages),
        values = WideGroupMessagesChoice.entries,
        selected = selected,
        label = labels::getValue,
        supportingText = stringResource(R.string.wide_group_messages_subtitle),
        onDismiss = onDismiss,
        onSelect = { choice ->
            onSelect(choice.override)
            onDismiss()
        },
    )
}
