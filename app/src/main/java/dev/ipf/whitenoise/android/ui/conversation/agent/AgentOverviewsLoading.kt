@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Agent details until every agent's session has been read, or the retry when the chat's page cannot load. One agent's
 * read can keep failing, so each turn already known to be running keeps its Stop above the state.
 *
 * The sheet grows upwards, so an agent that starts working joins on top and one that stops keeps its row. No Stop then
 * moves to where another agent's Stop was.
 */
@Composable
internal fun AgentOverviewsLoading(
    load: AgentOverviewLoad,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
) {
    val turns = rememberWorkingAgentTurns(controller, appState).takeUnless { readOnly }.orEmpty()
    val working = turns.map { it.agentPubkeyHex }
    val listed = remember(controller) { arrayOf(emptyList<String>()) }
    val agents = (working - listed[0].toSet()) + listed[0]
    SideEffect { listed[0] = agents }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = LocalWindowInfo.current.containerDpSize.height * SHEET_LIST_HEIGHT_SHARE)
            .fadingVerticalScroll(),
    ) {
        agents.forEach { hex ->
            key(hex) {
                Column(
                    Modifier.fillMaxWidth().padding(
                        horizontal = WhiteNoiseSpacing.SettingsSectionInset,
                        vertical = WhiteNoiseSpacing.Related,
                    ),
                    verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                ) {
                    AgentIdentityRow(
                        agentPubkeyHex = hex,
                        agentName = appState.displayNameForAccount(controller.conversationAccountRef, hex),
                        agentPictureUrl = conversationSenderAvatarUrl(hex, controller, appState),
                        allowRemoteAvatarFetch = !controller.remotePictureBlockedFor(hex),
                        agentPicture = rememberAgentAvatarPicture(hex, controller, appState, AgentOverviewAvatarSize),
                        status = (if (hex in working) AgentStatus.Working else AgentStatus.Idle).label,
                        stop = rememberAgentStop(turns, hex, controller, appState),
                    )
                }
            }
        }
        AgentActivityHistoryState(load.disconnected, !load.disconnected, empty = false, load.onRetry)
    }
}
