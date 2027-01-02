@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.pageInputGuard
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Agent details until every agent's session has been read, or the retry when the chat's page cannot load. One agent's
 * read can keep failing, so each turn already known to be running keeps its Stop above the state. Details opened for
 * [selectedAgentHex] show that agent alone, and those of a tapped turn always say how it is doing. While that agent is
 * blocked or has left, they list the other working agents and the Activity row instead.
 *
 * No Stop moves to where another agent's Stop was. The sheet grows upwards, so an agent that starts working joins on
 * top; a full list keeps the row at its top in place and has the new one above it. An agent that stops keeps its row,
 * and one that is blocked or leaves the chat leaves an empty space as tall as its row, as do the others once the agent
 * the details are for is back.
 */
@Composable
@Suppress("LongParameterList")
internal fun AgentOverviewsLoading(
    load: AgentOverviewLoad,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
    onOpenActivity: () -> Unit,
    turns: List<AgentItem> = rememberWorkingAgentTurns(controller, appState),
    selectedAgentHex: String? = null,
) {
    val tapped = LocalAgentLineTurn.current?.item?.agentPubkeyHex
    val opened = tapped ?: selectedAgentHex
    val left = opened != null && controller.allowedAgents(listOf(opened)).isEmpty()
    val working = tapped?.takeUnless { left }?.let(::listOf) ?: workingAgents(turns, opened.takeUnless { left })
    val listed = remember(controller, selectedAgentHex) { arrayOf(emptyList<String>()) }
    val heights = remember(controller) { HashMap<String, Int>() }
    val agents = (working - listed[0].toSet()) + listed[0]
    val shown =
        controller.allowedAgents(agents).filter { opened == null || left || it.equals(opened, ignoreCase = true) }
    SideEffect { listed[0] = agents }
    WhiteNoiseLazyColumn(
        Modifier
            .fillMaxWidth()
            .heightIn(max = LocalWindowInfo.current.containerDpSize.height * SHEET_LIST_HEIGHT_SHARE)
            .testTag(AGENT_OVERVIEWS_LOADING_TAG),
    ) {
        items(agents, key = { it }) { hex ->
            if (hex in shown) {
                Box(Modifier.onSizeChanged { heights[hex] = it.height }) {
                    LoadingAgentRow(hex, turns, appState, controller, readOnly)
                }
            } else {
                Spacer(Modifier.height(with(LocalDensity.current) { (heights[hex] ?: 0).toDp() }))
            }
        }
        if (left) item(key = ACTIVITY_KEY) { AgentActivityLink(onOpenActivity) }
        item(key = LOADING_STATE_KEY) { LoadingState(load) }
    }
}

/** The agents working on [turns], only [selected] when there is one. */
private fun workingAgents(
    turns: List<AgentItem>,
    selected: String?,
): List<String> {
    val working = turns.map { it.agentPubkeyHex }.distinctBy { it.lowercase() }
    return working.filter { selected == null || it.equals(selected, ignoreCase = true) }
}

/** One agent's identity while its session is not read yet, with the Stop of its turn among [turns]. */
@Composable
private fun LoadingAgentRow(
    hex: String,
    turns: List<AgentItem>,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
) {
    val status = if (turns.hasOneOf(hex)) AgentStatus.Working else AgentStatus.Idle
    Box(
        Modifier.fillMaxWidth().padding(
            horizontal = WhiteNoiseSpacing.SettingsSectionInset,
            vertical = WhiteNoiseSpacing.Related,
        ),
    ) {
        AgentIdentityRow(
            agentPubkeyHex = hex,
            agentName = appState.displayNameForAccount(controller.conversationAccountRef, hex),
            agentPictureUrl = conversationSenderAvatarUrl(hex, controller, appState),
            allowRemoteAvatarFetch = !controller.remotePictureBlockedFor(hex),
            agentPicture = rememberAgentAvatarPicture(hex, controller, appState, AgentOverviewAvatarSize),
            status = status.label,
            stop = rememberAgentStop(turns, hex, controller, appState, readOnly),
        )
    }
}

/**
 * The spinner, or the failure with its Retry. The spinner takes the room of the taller failure, which waits behind it
 * unseen and inert, so a read that fails moves no Stop above.
 */
@Composable
private fun LoadingState(load: AgentOverviewLoad) {
    Box(contentAlignment = Alignment.Center) {
        if (!load.disconnected) {
            Box(Modifier.pageInputGuard(active = false).alpha(0f)) {
                AgentActivityHistoryState(disconnected = true, loading = false, empty = false, onRetry = {})
            }
        }
        AgentActivityHistoryState(load.disconnected, !load.disconnected, empty = false, load.onRetry)
    }
}

internal const val AGENT_OVERVIEWS_LOADING_TAG = "agent.overviews.loading"
private const val ACTIVITY_KEY = "activity"
private const val LOADING_STATE_KEY = "state"
