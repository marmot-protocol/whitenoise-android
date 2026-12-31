package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.rememberKnownAgents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The chat's agents for the composer's agent button, most urgent first. Every agent in [knownAgents] or the loaded
 * timeline has a slot from the start, except one that only the chat's first page makes known, which waits for its
 * first read. A slot gains its overview once the chat's agent reads find the agent's session, and a failed read keeps
 * the last successful one.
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
    val timeline = controller.agentTimeline.rows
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
    val turns = reads.values.mapNotNull { it.turn }
    val disappeared = rememberDisappearedTurns(controller, turns)
    val read =
        remember(reads, allowedItems, viewer, disappeared) {
            agentOverviews(
                reads.values.mapNotNull { it.session },
                allowedItems.orEmpty(),
                viewer,
                turns,
                disappeared,
            ).map { AgentSelectorAgent(it, reads[it.agentPubkeyHex.lowercase()]?.activity ?: 0u) }
        }
    val slots = remember(agents, read, reads) { agentSelectorSlots(agents, read, reads.keys) }
    return slots.filter { !it.loading || controller.agentTimeline.sessionReads.lists(it.pubkeyHex) }
}

/**
 * Reads the agents for the life of a chat, each on its own schedule, so a slow or failing read holds back no other
 * agent. An agent's first request reads at once, and requests that arrive while it is read or within
 * [AGENT_SELECTOR_READ_THROTTLE_MS] afterwards fold into one read after that interval, so a stream of updates reads at
 * a steady pace instead of postponing every read. When [read] reports a failure the agent is read again after a delay
 * that doubles up to [AGENT_SELECTOR_RETRY_MAX_MS], unless a request comes first. An agent that leaves [agents] is no
 * longer read from the next request on.
 */
internal suspend fun agentSelectorReadLoop(
    triggers: ReceiveChannel<Unit>,
    agents: () -> List<String>,
    read: suspend (String) -> Boolean,
) = coroutineScope {
    val readers = HashMap<String, AgentReader>()
    for (request in triggers) {
        val current = agents().associateBy { it.lowercase() }
        (readers.keys - current.keys).forEach { readers.remove(it)?.job?.cancel() }
        current.forEach { (key, agent) ->
            val reader =
                readers.getOrPut(key) {
                    val requests = Channel<Unit>(Channel.CONFLATED)
                    AgentReader(requests, launch { readOnRequest(requests) { read(agent) } })
                }
            reader.requests.trySend(Unit)
        }
    }
}

/** One agent's read schedule: [requests] asks [job] for a read. */
private class AgentReader(
    val requests: Channel<Unit>,
    val job: Job,
)

/** Runs [read] on each of [requests], throttled, and again after a growing delay while it fails. */
private suspend fun readOnRequest(
    requests: ReceiveChannel<Unit>,
    read: suspend () -> Boolean,
) {
    var failed = false
    var retry = AGENT_SELECTOR_RETRY_MS
    while (true) {
        val requested =
            if (failed) {
                withTimeoutOrNull(retry) { requests.receive() } != null
            } else {
                requests.receive()
                true
            }
        failed = !read()
        retry =
            if (requested || !failed) {
                AGENT_SELECTOR_RETRY_MS
            } else {
                (retry * 2).coerceAtMost(AGENT_SELECTOR_RETRY_MAX_MS)
            }
        delay(AGENT_SELECTOR_READ_THROTTLE_MS)
    }
}

/** The loaded timeline's agent items in timeline order, without deleted or invalidated rows. */
internal fun windowAgentItems(
    timeline: List<AgentTimelineRow>,
    deletedMessageIds: Set<String>,
): List<AgentItem> =
    timeline.mapNotNull { row ->
        val source = row.source
        val usable = source.usable && source.messageId !in deletedMessageIds
        if (usable) row.item else null
    }

internal const val AGENT_SELECTOR_READ_THROTTLE_MS = 300L
internal const val AGENT_SELECTOR_RETRY_MS = 2_000L
internal const val AGENT_SELECTOR_RETRY_MAX_MS = 30_000L
