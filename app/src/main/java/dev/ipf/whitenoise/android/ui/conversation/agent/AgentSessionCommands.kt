package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.latestAgentSession
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance
import dev.ipf.whitenoise.android.ui.conversation.rememberTimelineDerived

/**
 * The slash commands of each agent that has worked in this chat, read from the agent's latest session item. Agents
 * are the senders of agent items seen in the loaded timeline; their sessions are read from MDK, as the activity sheet
 * reads them, again whenever a session row in the loaded timeline changes. Empty while there is none, so chats
 * without an agent session keep their ordinary composer.
 */
@Composable
internal fun rememberAgentCommandSets(controller: ConversationController): List<AgentCommandSet> {
    val windowAgents =
        rememberTimelineDerived(controller) { timeline ->
            timeline.mapNotNullTo(LinkedHashSet()) { row ->
                row.record.sender.takeIf { row.projected?.agentItem != null }
            }
        }
    // Scrolling away from the agent's rows keeps its commands for this chat.
    var agents by remember(controller) { mutableStateOf(emptySet<String>()) }
    if (!agents.containsAll(windowAgents)) SideEffect { agents = agents + windowAgents }
    val sessionVersions =
        rememberTimelineDerived(controller) { timeline ->
            timeline.mapNotNull { row ->
                row.projected
                    ?.takeIf { it.agentItem?.itemType == "session" }
                    ?.let { Triple(it.messageIdHex, it.agentItem?.version, it.deleted) }
            }
        }
    val account = controller.conversationAccountRef
    val blocks = controller.appState.runtimeMirrors.blocks
    val allowedAgents = (agents + windowAgents).filterNot { blocks.isBlockedOrUnresolved(account, it) }.toSet()
    val group = controller.group.groupIdHex
    var read by remember(controller) { mutableStateOf(emptyList<Pair<String, List<AgentSessionCommand>>>()) }
    LaunchedEffect(account, group, allowedAgents, sessionVersions) {
        if (account == null || allowedAgents.isEmpty()) {
            read = emptyList()
            return@LaunchedEffect
        }
        runCatchingCancellable {
            controller.appState.marmotIo {
                allowedAgents.mapNotNull { agent ->
                    val record = latestAgentSession(account, group, agent) ?: return@mapNotNull null
                    val item = AgentItemReader.read(TimelineProjector.toAppMessageRecord(record), record)
                    val commands = (item?.body as? AgentItemBody.Session)?.commands.orEmpty()
                    commands.takeIf { it.isNotEmpty() }?.let { agent to it }
                }
            }
        }.onSuccess { read = it }
    }
    // A group command reaches the agent through its mention, so an agent that has left offers none.
    val checkMembership = !controller.isDm && controller.membersLoaded
    val memberIds =
        if (checkMembership) controller.members.mapTo(HashSet()) { it.memberIdHex.lowercase() } else emptySet()
    // Names are read here so a nickname or profile change relabels the list.
    val sets =
        read
            .filterNot { (agent, _) -> blocks.isBlockedOrUnresolved(account, agent) }
            .filter { (agent, _) -> !checkMembership || agent.lowercase() in memberIds }
            .map { (agent, commands) ->
                AgentCommandSet(agent, controller.appState.displayNameForAccount(account, agent), commands)
            }
    // Rebuilt on every recomposition here; an equal list keeps its instance so the composer skips.
    return rememberEqualInstance(sets)
}
