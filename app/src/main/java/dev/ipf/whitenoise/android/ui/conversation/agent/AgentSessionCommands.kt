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
 * are the senders of agent items seen in the loaded timeline and the roster's known agents; their sessions are read
 * from MDK, as the activity sheet reads them, again whenever a session row in the loaded timeline changes. A failed
 * read keeps the previous commands and is retried. Keep known agents with no commands so the composer can distinguish
 * a draft addressed to one of them from a draft addressed to a person.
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
    val rosterAgents = rememberRosterAgents(controller)
    val seenAgents = (agents + windowAgents + rosterAgents).distinctBy { it.lowercase() }
    val allowedAgents = seenAgents.filterNot { blocks.isBlockedOrUnresolved(account, it) }.toSet()
    val group = controller.group.groupIdHex
    var read by remember(controller, account, group) { mutableStateOf(emptyMap<String, List<AgentSessionCommand>>()) }
    LaunchedEffect(account, group, allowedAgents, sessionVersions) {
        if (account == null || allowedAgents.isEmpty()) {
            read = emptyMap()
            return@LaunchedEffect
        }
        read =
            readUntilSuccess {
                runCatchingCancellable {
                    controller.appState.marmotIo {
                        allowedAgents.associateWith { agent ->
                            val record = latestAgentSession(account, group, agent) ?: return@associateWith emptyList()
                            val item = AgentItemReader.read(TimelineProjector.toAppMessageRecord(record), record)
                            (item?.body as? AgentItemBody.Session)?.commands.orEmpty()
                        }
                    }
                }.getOrNull()
            }
    }
    // A group command reaches the agent through its mention, so an agent that has left offers none.
    val memberIds =
        if (!controller.isDm && controller.membersLoaded) controller.members.map { it.memberIdHex } else null
    val availableAgents = availableAgentCommandIds(allowedAgents, memberIds)
    val sets =
        seenAgents.map { agent ->
            val commands = if (agent in availableAgents) read[agent].orEmpty() else emptyList()
            val name = if (commands.isEmpty()) "" else controller.appState.displayNameForAccount(account, agent)
            AgentCommandSet(agent, name, commands)
        }
    // Rebuilt on every recomposition here; an equal list keeps its instance so the composer skips.
    return rememberEqualInstance(sets)
}

/** Keeps all seen agents in a DM or until a group roster loads, then keeps only current members. */
internal fun availableAgentCommandIds(
    agentIds: Set<String>,
    memberIds: List<String>?,
): Set<String> {
    val members = memberIds?.mapTo(HashSet()) { it.lowercase() } ?: return agentIds
    return agentIds.filterTo(LinkedHashSet()) { it.lowercase() in members }
}
