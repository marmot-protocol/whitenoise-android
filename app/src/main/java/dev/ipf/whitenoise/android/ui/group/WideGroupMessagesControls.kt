@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.WideGroupMessagesOverride
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.state.wideGroupMessagesGlobalDefault
import dev.ipf.whitenoise.android.state.wideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink

internal const val WIDE_GROUP_MESSAGES_CHAT_ROW_TAG = "chat_info.wide_group_messages"

/** Three-way per-group selection mapped onto the nullable override store. */
internal enum class WideGroupMessagesChoice(
    val override: WideGroupMessagesOverride?,
) {
    Default(null),
    On(WideGroupMessagesOverride.ON),
    Off(WideGroupMessagesOverride.OFF),
}

/** Converts a stored per-group override into the corresponding picker choice. */
internal fun wideGroupMessagesChoiceFor(override: WideGroupMessagesOverride?): WideGroupMessagesChoice =
    when (override) {
        null -> WideGroupMessagesChoice.Default
        WideGroupMessagesOverride.ON -> WideGroupMessagesChoice.On
        WideGroupMessagesOverride.OFF -> WideGroupMessagesChoice.Off
    }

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

/** Precomputes localized choice labels for the per-group [ChoiceDialog]. */
@Composable
internal fun wideGroupMessagesChoiceLabels(globalDefaultEnabled: Boolean): Map<WideGroupMessagesChoice, String> =
    WideGroupMessagesChoice.entries.associateWith { choice ->
        stringResource(wideGroupMessagesLabelRes(choice.override, globalDefaultEnabled))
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

/** Per-group Default/On/Off picker; reads and writes the override for the chat's bound account. */
@Composable
internal fun WideGroupMessagesPickerDialog(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    onDismiss: () -> Unit,
) {
    val groupIdHex = controller.group.groupIdHex
    val accountRef = controller.boundAccountRef
    val labels = wideGroupMessagesChoiceLabels(appState.wideGroupMessagesGlobalDefault)
    val currentOverride = appState.wideGroupMessagesOverrideInGroup(groupIdHex, accountRef = accountRef)
    ChoiceDialog(
        title = stringResource(R.string.wide_group_messages),
        values = WideGroupMessagesChoice.entries,
        selected = wideGroupMessagesChoiceFor(currentOverride),
        label = labels::getValue,
        supportingText = stringResource(R.string.wide_group_messages_subtitle),
        onDismiss = onDismiss,
        onSelect = { choice ->
            onDismiss()
            appState.updateWideGroupMessagesOverrideInGroup(groupIdHex, choice.override, accountRef = accountRef)
        },
    )
}
