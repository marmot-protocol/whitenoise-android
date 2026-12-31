@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canSendAgentControl
import dev.ipf.whitenoise.android.ui.common.pageInputGuard

/**
 * Stop for the turn [agentPubkeyHex] is working on, or null while it has none in [turns], the running turns from
 * [rememberWorkingAgentTurns], and while the viewer cannot send controls, as in a [readOnly] chat. In Agent details
 * opened from a turn's line it is that turn's Stop or none, whatever else the agent works on. It is bound to one turn
 * and shares the turn's request progress, so the agent menu, Agent details and the turn's line in the activity log read
 * Stopping together.
 */
@Composable
internal fun rememberAgentStop(
    turns: List<AgentItem>,
    agentPubkeyHex: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    readOnly: Boolean = false,
): AgentItemActions? {
    val canSend = controller.canSendAgentControl && !controller.group.pendingConfirmation && !readOnly
    val line = currentAgentLineTurn(agentPubkeyHex)
    val turn =
        if (line != null) {
            line.item.takeIf { line.canStop }
        } else {
            turns.firstOrNull { it.agentPubkeyHex.equals(agentPubkeyHex, ignoreCase = true) }
        }
    if (turn == null || !canSend) return null
    return key(turn.rowId) {
        val progress = rememberAgentRequestProgress(controller)
        rememberAgentRequestSender(turn, controller, appState, progress).stopActions(
            agentName = appState.displayNameForAccount(controller.conversationAccountRef, turn.agentPubkeyHex),
            enabled = true,
        )
    }
}

/**
 * Each entry with the Stop of its agent's running turn, if it has one. An agent with no session read yet has no status
 * of its own, and is working while it has such a turn.
 */
@Composable
internal fun List<AgentSelectorEntry>.withStops(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): List<AgentSelectorEntry> {
    val turns = rememberWorkingAgentTurns(controller, appState)
    return map { entry ->
        key(entry.pubkeyHex) {
            val stop = rememberAgentStop(turns, entry.pubkeyHex, controller, appState)
            val works = turns.hasOneOf(entry.pubkeyHex)
            entry.copy(stop = stop, status = entry.status ?: AgentStatus.Working.takeIf { works })
        }
    }
}

/** Stop as a control named after [agentName]: it interrupts this sender's turn and shows how that request is doing. */
internal fun AgentRequestSender.stopActions(
    agentName: String,
    enabled: Boolean,
): AgentItemActions =
    AgentItemActions(
        agentName = agentName,
        enabled = enabled,
        rowId = rowId,
        status = status,
        onSend = ::send,
        noResponse = noResponse,
    )

/** The same entry with a Stop that does nothing once [accepts] is false, as when the menu closes under a tap. */
internal fun AgentSelectorEntry.stoppingWhile(accepts: () -> Boolean): AgentSelectorEntry =
    copy(stop = stop?.let { stop -> stop.copy(onSend = { if (accepts()) stop.onSend(it) }) })

/**
 * The agent menu's Stop: one small icon beside the agent's name. Its place is there and inert while the agent has no
 * open turn, so a turn that starts or ends under the finger moves nothing and Stop never lands where another button
 * was. The icon belongs to one turn: when the next one takes its place, a press still held on the old one is dropped.
 */
@Composable
internal fun AgentMenuStop(entry: AgentSelectorEntry) {
    val stop = entry.stop
    if (stop == null) {
        Box(Modifier.size(AgentMenuStopTarget).pageInputGuard(active = false))
        return
    }
    key(stop.rowId) { AgentMenuStopIcon(stop, Modifier.testTag("$AGENT_MENU_STOP_TAG_PREFIX.${entry.pubkeyHex}")) }
}

@Composable
private fun AgentMenuStopIcon(
    stop: AgentItemActions,
    modifier: Modifier,
) {
    val words = stringResource(R.string.agent_turn_stop)
    val description = stringResource(R.string.agent_turn_stop_description, stop.agentName)
    val stopping = stringResource(R.string.agent_turn_stopping)
    IconButton(
        onClick = { stop.onSend(AgentRequest.Interrupt(words = words)) },
        enabled = stop.canSend,
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier =
            modifier
                .size(AgentMenuStopTarget)
                .semantics {
                    contentDescription = description
                    if (stop.status != AgentRequestStatus.Idle) stateDescription = stopping
                },
    ) {
        Icon(painterResource(R.drawable.ic_stop), contentDescription = null, Modifier.size(24.dp))
    }
}

/** What a pending or unanswered Stop says in place of the agent's status; null while there is nothing to add. */
@Composable
internal fun AgentItemActions.stopStatusText(): String? =
    when {
        status != AgentRequestStatus.Idle -> stringResource(R.string.agent_turn_stopping)
        canRetry -> stringResource(R.string.agent_request_unanswered)
        else -> null
    }

/** Every line [stopStatusText] can give. */
@Composable
internal fun stopStatusTexts(): List<String> {
    val unanswered = stringResource(R.string.agent_request_unanswered)
    return listOf(stringResource(R.string.agent_turn_stopping), unanswered)
}

private val AgentMenuStopTarget = 48.dp
internal const val AGENT_MENU_STOP_TAG_PREFIX = "composer.agent.menu.stop"
