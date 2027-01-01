@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoiceRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Renders a session item as its divider and, when the viewer may control the session, a toggle that reveals the session
 * controls.
 */
@Composable
internal fun AgentSessionContent(
    item: AgentItem,
    actions: AgentItemActions,
    modifier: Modifier = Modifier,
) {
    val session = item.body as? AgentItemBody.Session ?: return
    var expanded by rememberSaveable(item.rowId) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        AgentSessionDivider(item, actions.agentName)
        if (actions.sessionControls) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                val label = if (expanded) R.string.group_system_hide_details else R.string.agent_session_controls
                Text(stringResource(label))
            }
            AgentActivityDetailsReveal(expanded, rememberAgentDisclosure(item.rowId, expanded)) {
                // Each setting already animates its height. An outer size tween would lag behind it.
                AgentSessionControls(
                    session,
                    item.sessionCanSend,
                    actions.copy(enabled = expanded && actions.enabled),
                    Modifier.padding(horizontal = WhiteNoiseSpacing.Related),
                )
            }
        }
    }
}

/**
 * Lists the new-session button, each setting, the agent's own actions and its slash-command help, with requests
 * disabled while the viewer cannot send. Settings and New session act on the current session item whatever its state
 * (D-175, D-190); without [sessionCanSend] only own actions stay disabled.
 */
@Composable
private fun AgentSessionControls(
    session: AgentItemBody.Session,
    sessionCanSend: Boolean,
    actions: AgentItemActions,
    modifier: Modifier,
) {
    val newSession = stringResource(R.string.agent_session_new)
    val rights = session.rights
    val viewer = actions.viewerPubkeyHex
    val canPrompt = actions.canSend && rights.allowsPrompt(viewer)
    val canRunOwnActions = canPrompt && sessionCanSend
    Column(modifier.fillMaxWidth()) {
        AgentRequestStatusLabel(actions)
        // Settings read as rows with their current value; the session's actions follow as buttons.
        session.settings.forEach { setting ->
            val allowed = actions.enabled && rights.allowsChange(setting, viewer)
            AgentSessionSettingControl(setting, actions.copy(enabled = allowed))
        }
        TextButton(
            enabled = canPrompt,
            onClick = { if (canPrompt) actions.onSend(AgentRequest.NewSession(newSession)) },
        ) {
            Text(newSession)
        }
        session.actions.forEach { action ->
            TextButton(
                enabled = canRunOwnActions,
                onClick = { if (canRunOwnActions) actions.onSend(AgentRequest.Own(action.id, action.label)) },
            ) {
                Text(action.label)
            }
            action.description?.let { AgentSessionHelp(it) }
        }
        session.commands.forEach { command ->
            val help = listOfNotNull("/${command.name}", command.hint, command.description).joinToString(" ")
            AgentSessionHelp(help)
        }
    }
}

/** Folder paths are the only open-ended values. Never ask people to type a model or a permission flag. */
internal val AgentSessionSetting.needsPath: Boolean
    get() = options.isEmpty() && (id == "folder" || id == "cwd")

/**
 * The choice list follows the current session, even when choices arrive while it is open. A typed path outlives the
 * closed row, so a request the send step refuses can be corrected by opening the setting again.
 */
@Composable
internal fun AgentSessionSettingControl(
    setting: AgentSessionSetting,
    actions: AgentItemActions,
) {
    var expanded by rememberSaveable(setting.id) { mutableStateOf(false) }
    val input = remember(setting.id, setting.value) { TextFieldState(initialText = setting.value.orEmpty()) }
    AgentSessionSettingRow(setting, expanded, actions.canSend) { expanded = !expanded }
    val apply: (String) -> Unit = { value ->
        if (expanded && actions.canSend) {
            expanded = false
            actions.onSend(AgentRequest.Set(setting.id, value, setting.requestSummary(value)))
        }
    }
    AgentActivityDetailsReveal(expanded, rememberAgentDisclosure(setting.id, expanded)) { modifier ->
        Column(modifier) {
            if (setting.needsPath) {
                AgentSessionSettingInput(setting, input, expanded && actions.canSend, apply)
            } else {
                setting.choiceNotice?.let { AgentSessionHelp(stringResource(it)) }
                Column(Modifier.selectableGroup()) {
                    setting.options.forEach { value ->
                        val words = setting.optionText(value)
                        WhiteNoiseChoiceRow(
                            title = words.shown,
                            subtitle = words.exact,
                            selected = value == setting.value,
                            onClick = { apply(value) },
                            enabled = actions.canSend && value != setting.value,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A setting as a disclosure row: its name, its current value beneath with the exact id or mode, and the shared
 * chevron. The row carries the expanded or collapsed state for assistive technologies.
 */
@Composable
private fun AgentSessionSettingRow(
    setting: AgentSessionSetting,
    expanded: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val disclosureState =
        stringResource(if (expanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = AgentSettingRowMinHeight)
                .clickable(enabled = enabled, role = Role.Button, onClick = onToggle)
                .semantics(mergeDescendants = true) { stateDescription = disclosureState }
                .padding(horizontal = WhiteNoiseSpacing.Related, vertical = WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = setting.label,
                style = MaterialTheme.typography.bodyLarge,
                color =
                    if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            setting.value?.let { value ->
                val words = setting.optionText(value)
                listOfNotNull(words.shown, words.exact).forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        DisclosureChevron(expanded, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Material's two-line list row height for a setting and its value. */
private val AgentSettingRowMinHeight = 56.dp

/** Edits [input] as free text, enabling Apply only for a non-blank value that differs from the current one. */
@Composable
private fun AgentSessionSettingInput(
    setting: AgentSessionSetting,
    input: TextFieldState,
    enabled: Boolean,
    onApply: (String) -> Unit,
) {
    val value = input.text.toString().trim()
    WhiteNoiseTextField(
        state = input,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(setting.label) },
    )
    TextButton(
        enabled = enabled && value.isNotEmpty() && value != setting.value,
        onClick = { onApply(value) },
    ) {
        Text(stringResource(R.string.agent_session_apply))
    }
}

/** Secondary help text under a session action or command. */
@Composable
private fun AgentSessionHelp(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.Related, vertical = WhiteNoiseSpacing.Related),
    )
}
