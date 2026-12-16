package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.rememberKnownAgents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The chat's agents for the composer's agent button, most urgent first. Every agent in [knownAgents] or the loaded
 * timeline has a slot from the start; a slot gains its overview once the chat's agent reads find the agent's session,
 * and a failed read keeps the last successful one.
 *
 * The activity sheet's overview opens its own page of the chat's activity. The composer stays on screen for the whole
 * chat, so it reads less: the agent items already in the loaded [ConversationController.timeline], plus each agent's
 * latest session and turn from [ConversationAgentSessions]. An approval or question counts towards the status only
 * while its row is loaded. Nothing runs until [knownAgents] names an agent.
 */
@Composable
internal fun rememberAgentSelectorAgents(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    knownAgents: List<String>,
): List<AgentSelectorSlot> {
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    if (account == null || knownAgents.isEmpty()) return emptyList()
    val roster = controller.verifiedAgentRoster()

    fun allowed(agent: String): Boolean {
        if (roster != null && agent.lowercase() !in roster) return false
        return !blocks.isBlockedOrUnresolved(account, agent)
    }

    val allowedKnown = knownAgents.filter(::allowed)
    val viewer = controller.conversationAccountIdHex
    val timeline = controller.timeline
    val deleted = controller.deletedMessageIds
    val items by produceState<List<AgentItem>?>(null, timeline, deleted) {
        value = withContext(Dispatchers.Default) { windowAgentItems(timeline, deleted) }
    }
    val allowedItems = items?.filter { allowed(it.agentPubkeyHex) }
    val agents =
        remember(allowedKnown, allowedItems, viewer) {
            (allowedKnown + allowedItems.orEmpty().map { it.agentPubkeyHex })
                .distinctBy { it.lowercase() }
                .filterNot { it.equals(viewer, ignoreCase = true) }
        }
    LaunchedEffect(account, agents) {
        if (agents.isNotEmpty()) appState.rememberKnownAgents(account, agents)
    }
    val sessions = rememberConversationAgentSessions(controller)
    sessions.See(agents)
    val allowedKeys = agents.mapTo(HashSet()) { it.lowercase() }
    val reads = sessions.reads.filterKeys { it in allowedKeys }
    val read =
        remember(reads, allowedItems, viewer) {
            val loaded = reads.values
            agentOverviews(
                loaded.mapNotNull { it.session },
                allowedItems.orEmpty(),
                viewer,
                loaded.mapNotNull { it.turn },
            ).map { AgentSelectorAgent(it, reads[it.agentPubkeyHex.lowercase()]?.activity ?: 0u) }
        }
    return remember(agents, read, reads) { agentSelectorSlots(agents, read, reads.keys) }
}

/**
 * Reads the agents for the life of a chat. The first request reads at once; requests that arrive while a read runs or
 * within [AGENT_SELECTOR_READ_THROTTLE_MS] of its start fold into one read after that interval, so a stream of updates
 * reads at a steady pace instead of postponing every read. An agent whose read fails keeps its last result and is read
 * again on its own after a delay that doubles up to [AGENT_SELECTOR_RETRY_MAX_MS], unless a request comes first.
 * [initial] holds results from an earlier run, keyed by lowercase key, which a restarted loop keeps until reads
 * succeed.
 */
internal suspend fun <T : Any> agentSelectorReadLoop(
    triggers: ReceiveChannel<Unit>,
    agents: () -> List<String>,
    read: suspend (String) -> T?,
    initial: Map<String, T> = emptyMap(),
    publish: (Map<String, T>) -> Unit,
) {
    var results = initial
    var failed = emptyList<String>()
    var retry = AGENT_SELECTOR_RETRY_MS
    while (true) {
        val requested =
            if (failed.isEmpty()) {
                triggers.receive()
                true
            } else {
                withTimeoutOrNull(retry) { triggers.receive() } != null
            }
        val wanted = if (requested) agents() else failed
        val fresh = wanted.associateWith { read(it) }
        failed = fresh.filterValues { it == null }.keys.toList()
        retry =
            if (requested || failed.isEmpty()) {
                AGENT_SELECTOR_RETRY_MS
            } else {
                (retry * 2).coerceAtMost(AGENT_SELECTOR_RETRY_MAX_MS)
            }
        val keys = agents().mapTo(HashSet()) { it.lowercase() }
        results =
            (results + fresh.mapNotNull { (agent, value) -> value?.let { agent.lowercase() to it } })
                .filterKeys { it in keys }
        publish(results)
        delay(AGENT_SELECTOR_READ_THROTTLE_MS)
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

internal const val AGENT_SELECTOR_READ_THROTTLE_MS = 300L
internal const val AGENT_SELECTOR_RETRY_MS = 2_000L
internal const val AGENT_SELECTOR_RETRY_MAX_MS = 30_000L
