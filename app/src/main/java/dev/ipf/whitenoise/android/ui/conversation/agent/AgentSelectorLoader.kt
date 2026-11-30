package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.latestAgentSession
import dev.ipf.whitenoise.android.state.latestAgentTurn
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The chat's agents for the composer's agent button, most urgent first, or none until their sessions are read.
 *
 * The activity sheet's overview opens its own page of the chat's activity. The composer stays on screen for the whole
 * chat, so it reads less: the agent items already in the loaded [ConversationController.timeline], plus each agent's
 * latest session and turn from MDK, re-read when the timeline or a session changes. An approval or question counts
 * towards the status only while its row is loaded. Nothing runs until [knownAgents] names an agent.
 */
@Composable
internal fun rememberAgentSelectorAgents(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    knownAgents: List<String>,
): List<AgentSelectorAgent> {
    val account = controller.conversationAccountRef
    if (account == null || knownAgents.isEmpty()) return emptyList()
    val group = controller.group.groupIdHex
    val viewer = controller.conversationAccountIdHex
    val timeline = controller.timeline
    val deleted = controller.deletedMessageIds
    val items by produceState<List<AgentItem>?>(null, timeline, deleted) {
        value = withContext(Dispatchers.Default) { windowAgentItems(timeline, deleted) }
    }
    val agents =
        remember(knownAgents, items, viewer) {
            (knownAgents + items.orEmpty().map { it.agentPubkeyHex })
                .distinctBy { it.lowercase() }
                .filterNot { it.equals(viewer, ignoreCase = true) }
        }
    val changes = remember(controller, account, group) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(changes) { observeAgentSessionChanges(controller, account, group, changes) }
    var reads by remember(changes) { mutableStateOf<AgentSelectorReads?>(null) }
    // A newer timeline or agent list cancels the pending read; the first read waits for the timeline to settle too.
    LaunchedEffect(changes, agents, items) {
        if (items == null || agents.isEmpty()) return@LaunchedEffect
        delay(AGENT_SELECTOR_READ_DEBOUNCE_MS)
        reads = appState.readAgentSelectorSessions(account, group, agents)
        for (ignored in changes) {
            delay(AGENT_SESSION_REFRESH_MS)
            reads = appState.readAgentSelectorSessions(account, group, agents)
        }
    }
    return remember(reads, items, viewer) {
        val loaded = reads ?: return@remember emptyList()
        agentOverviews(loaded.sessions, items.orEmpty(), viewer, loaded.turns)
            .map { AgentSelectorAgent(it, loaded.activity[it.agentPubkeyHex.lowercase()] ?: 0u) }
            .byUrgency()
    }
}

/** The loaded timeline's agent items in timeline order, without deleted or invalidated rows. */
internal fun windowAgentItems(
    timeline: List<TimelineMessage>,
    deletedMessageIds: Set<String>,
): List<AgentItem> =
    timeline.mapNotNull { row ->
        val record = row.projected ?: return@mapNotNull null
        val usable =
            record.agentItem != null &&
                !record.deleted &&
                record.invalidationStatus == null &&
                record.messageIdHex !in deletedMessageIds
        if (usable) AgentItemReader.read(row.record, record) else null
    }

/** Each agent's latest session and turn, and when the newer of the two landed, keyed by lowercase agent key. */
private class AgentSelectorReads(
    val sessions: List<AgentItem>,
    val turns: List<AgentItem>,
    val activity: Map<String, ULong>,
)

/** Reads each agent's latest usable session and turn on the Marmot I/O dispatcher; a failed read lists none. */
private suspend fun WhiteNoiseAppState.readAgentSelectorSessions(
    account: String,
    group: String,
    agents: List<String>,
): AgentSelectorReads =
    runCatchingCancellable {
        marmotIo {
            fun read(record: TimelineMessageRecordFfi?) =
                record?.let {
                    AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it)
                }
            val rows =
                agents.map { agent ->
                    agent to (latestAgentSession(account, group, agent) to latestAgentTurn(account, group, agent))
                }
            AgentSelectorReads(
                sessions = rows.mapNotNull { (_, pair) -> read(pair.first) },
                turns = rows.mapNotNull { (_, pair) -> read(pair.second) },
                activity =
                    rows.associate { (agent, pair) ->
                        agent.lowercase() to maxOf(pair.first?.timelineAt ?: 0u, pair.second?.timelineAt ?: 0u)
                    },
            )
        }
    }.getOrDefault(AgentSelectorReads(emptyList(), emptyList(), emptyMap()))

private const val AGENT_SELECTOR_READ_DEBOUNCE_MS = 300L
