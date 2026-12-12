@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AgentSessionTitleMode
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentSessionTitlePreferences
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.conversation.agent.agentActivityDetailsRow
import dev.ipf.whitenoise.android.ui.conversation.agent.hasUsableAgentItem
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink

/**
 * The agent rows of chat details: the agents' activity, and whether the header shows the newest agent session title
 * in place of the chat name. Both rows appear wherever chat details offer agent activity.
 */
internal fun SettingsGroupScope.agentChatRows(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    activityTitle: String?,
    onOpenActivity: (() -> Unit)?,
) {
    if (onOpenActivity == null) return
    agentActivityDetailsRow(activityTitle, onOpenActivity)
    // The title only exists for chats an agent has posted in, so other chats keep a plain details page. A history jump
    // can load a window without agent rows, so a chat that already opted in or out keeps its row to change that.
    val titles = appState.agentSessionTitlePreferences
    val deleted = controller.deletedMessageIds
    val chosen = titles.mode(controller.boundAccountRef, controller.group.groupIdHex) != AgentSessionTitleMode.Inherit
    if (!chosen && controller.timeline.none { it.projected?.hasUsableAgentItem(deleted) == true }) return
    row("agent_session_title") { context ->
        var open by rememberSaveable { mutableStateOf(false) }
        val preferences = appState.agentSessionTitlePreferences
        val account = controller.boundAccountRef
        val group = controller.group.groupIdHex
        val mode = preferences.mode(account, group)
        val label = agentSessionTitleModeLabel(preferences.showByDefault)
        SettingsLink(
            context = context,
            title = stringResource(R.string.agent_session_title_chat_name),
            subtitle = stringResource(R.string.agent_session_title_chat_name_subtitle),
            value = label(mode),
            onClick = { open = true },
            leading = { SettingsLeadingIcon(R.drawable.ic_text_fields) },
        )
        if (open) {
            ChoiceDialog(
                title = stringResource(R.string.agent_session_title_chat_name),
                values = AgentSessionTitleMode.entries,
                selected = mode,
                label = label,
                onDismiss = { open = false },
                modifier = Modifier.testTag(AGENT_SESSION_TITLE_DIALOG_TAG),
                onSelect = {
                    open = false
                    preferences.updateMode(account, group, it)
                },
            )
        }
    }
}

/** Labels for the three choices; following the default names what the default currently is. */
@Composable
private fun agentSessionTitleModeLabel(showByDefault: Boolean): (AgentSessionTitleMode) -> String {
    val inherit =
        stringResource(
            if (showByDefault) R.string.tts_auto_read_use_default_on else R.string.tts_auto_read_use_default_off,
        )
    val on = stringResource(R.string.tts_auto_read_override_on)
    val off = stringResource(R.string.tts_auto_read_override_off)
    return { mode ->
        when (mode) {
            AgentSessionTitleMode.Inherit -> inherit
            AgentSessionTitleMode.On -> on
            AgentSessionTitleMode.Off -> off
        }
    }
}

internal const val AGENT_SESSION_TITLE_DIALOG_TAG = "chat_info.agent_session_title.dialog"
