@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Layer 1 settings hubs (unheaded 1-line rows aligned with Regular Settings), followed by the
 * isolated bottom danger card.
 */
@Composable
@NonRestartableComposable
internal fun GroupDetailsOverviewLifecycle(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val subScreens = inputs.sheets.subScreens
    val isDm = inputs.sheets.isDm
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.Related).testTag("chat_info.technical"),
    ) {
        chatSettingsHubRow {
            subScreens.open(ChatDetailsDestination.ChatSettings)
        }
        if (!isDm) {
            groupManagementRow(isAdmin = inputs.canEdit) {
                subScreens.open(ChatDetailsDestination.GroupManagement)
            }
        } else {
            dmRelaysRow {
                subScreens.open(ChatDetailsDestination.Relays)
            }
        }
        developerToolsRow {
            subScreens.open(ChatDetailsDestination.GroupInfo)
        }
    }
    GroupDetailsDangerGroup(inputs, actions)
}

private fun SettingsGroupScope.chatSettingsHubRow(onOpen: () -> Unit) {
    row("chat_settings") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.chat_settings_section),
            routeKey = "chat-settings",
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.chat_settings"),
            leading = { SettingsLeadingIcon(R.drawable.ic_tune) },
        )
    }
}

private fun SettingsGroupScope.groupManagementRow(
    isAdmin: Boolean,
    onOpen: () -> Unit,
) {
    row("group_management") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(if (isAdmin) R.string.group_management_title else R.string.group_policy_section),
            explanation = stringResource(R.string.explanation_chat_info_group_management),
            routeKey = "group-management",
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.group_management"),
            leading = { SettingsLeadingIcon(R.drawable.ic_admin_panel_settings) },
        )
    }
}

private fun SettingsGroupScope.dmRelaysRow(onOpen: () -> Unit) {
    row("relays") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(groupRelaysTitleRes(isDm = true)),
            routeKey = "relays",
            explanation = stringResource(R.string.explanation_chat_info_relays),
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.relays"),
            leading = { SettingsLeadingIcon(R.drawable.ic_settings_cell_tower) },
        )
    }
}

private fun SettingsGroupScope.developerToolsRow(onOpen: () -> Unit) {
    row("developer_tools") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.developer_tools),
            routeKey = "group-info",
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.developer_tools"),
            leading = { SettingsLeadingIcon(R.drawable.ic_settings_handyman) },
        )
    }
}
