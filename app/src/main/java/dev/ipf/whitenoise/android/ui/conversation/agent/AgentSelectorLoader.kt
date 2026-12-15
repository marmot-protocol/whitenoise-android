package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import dev.ipf.whitenoise.android.state.rememberKnownAgents
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The chat's agents for the composer's agent button, most urgent first. Every agent in [knownAgents] or the loaded
 * timeline has a slot from the start; a slot gains its overview once a read finds the agent's session, and a failed
 * read keeps the last successful one.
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
): List<AgentSelectorSlot> {
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    if (account == null || knownAgents.isEmpty()) return emptyList()
    val allowedKnown = knownAgents.filterNot { blocks.isBlockedOrUnresolved(account, it) }
    val group = controller.group.groupIdHex
    val viewer = controller.conversationAccountIdHex
    val timeline = controller.timeline
    val deleted = controller.deletedMessageIds
    val items by produceState<List<AgentItem>?>(null, timeline, deleted) {
        value = withContext(Dispatchers.Default) { windowAgentItems(timeline, deleted) }
    }
    val allowedItems = items?.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val agents =
        remember(allowedKnown, allowedItems, viewer) {
            (allowedKnown + allowedItems.orEmpty().map { it.agentPubkeyHex })
                .distinctBy { it.lowercase() }
                .filterNot { it.equals(viewer, ignoreCase = true) }
        }
    LaunchedEffect(account, agents) {
        if (agents.isNotEmpty()) appState.rememberKnownAgents(account, agents)
    }
    val changes = remember(controller, account, group) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(changes) { observeAgentSessionChanges(controller, account, group, changes) }
    val reads =
        rememberAgentSelectorReads(
            triggers = changes,
            agents = agents,
            inputs = (agents to allowedItems).takeIf { allowedItems != null },
        ) { agent -> appState.readAgentSelectorSession(account, group, agent) }
    val read =
        remember(reads, allowedItems, viewer, agents) {
            val allowedKeys = agents.mapTo(HashSet()) { it.lowercase() }
            val loaded = reads.filterKeys { it in allowedKeys }.values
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
 * Each of [agents]' last successful [read], keyed by lowercase agent key, for the chat whose session changes arrive on
 * [triggers]. A new chat starts empty, and a read started for an earlier chat never lands in a later one. A new
 * [inputs] value, like a session change, asks for a read; nothing is asked while [inputs] is null.
 */
@Composable
internal fun <T : Any> rememberAgentSelectorReads(
    triggers: Channel<Unit>,
    agents: List<String>,
    inputs: Any?,
    read: suspend (String) -> T?,
): Map<String, T> {
    var reads by remember(triggers) { mutableStateOf(emptyMap<String, T>()) }
    val currentAgents by rememberUpdatedState(agents)
    val currentRead by rememberUpdatedState(read)
    LaunchedEffect(triggers, inputs) { if (inputs != null) triggers.trySend(Unit) }
    LaunchedEffect(triggers) {
        agentSelectorReadLoop(triggers, { currentAgents }, { currentRead(it) }) { reads = it }
    }
    return reads
}

/**
 * Reads the agents for the life of a chat. The first request reads at once; requests that arrive while a read runs or
 * within [AGENT_SELECTOR_READ_THROTTLE_MS] of its start fold into one read after that interval, so a stream of updates
 * reads at a steady pace instead of postponing every read. An agent whose read fails keeps its last result and is read
 * again on its own after a delay that doubles up to [AGENT_SELECTOR_RETRY_MAX_MS], unless a request comes first.
 */
internal suspend fun <T : Any> agentSelectorReadLoop(
    triggers: ReceiveChannel<Unit>,
    agents: () -> List<String>,
    read: suspend (String) -> T?,
    publish: (Map<String, T>) -> Unit,
) {
    var results = emptyMap<String, T>()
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

/** An agent's latest session and turn, and when the newer of the two landed. */
internal class AgentSelectorRead(
    val session: AgentItem?,
    val turn: AgentItem?,
    val activity: ULong,
    val settlementRow: TimelineMessageRecordFfi?,
)

/** Reads the agent's latest usable session and turn on the Marmot I/O dispatcher; null when the read fails. */
internal suspend fun WhiteNoiseAppState.readAgentSelectorSession(
    account: String,
    group: String,
    agent: String,
): AgentSelectorRead? =
    runCatchingCancellable {
        marmotIo {
            fun read(record: TimelineMessageRecordFfi?) =
                record?.let {
                    AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it)
                }
            val session = latestAgentSession(account, group, agent)
            val turn = latestAgentTurn(account, group, agent)
            AgentSelectorRead(
                session = read(session),
                settlementRow = session?.takeIf { !it.agentItem?.settles.isNullOrEmpty() },
                turn = read(turn),
                activity = maxOf(session?.timelineAt ?: 0u, turn?.timelineAt ?: 0u),
            )
        }
    }.getOrNull()

/**
 * Runs [read] until it returns a result, waiting [AGENT_SELECTOR_RETRY_MS] after the first failure and doubling up to
 * [AGENT_SELECTOR_RETRY_MAX_MS], as the composer's agent button retries. A caller that stores only what this returns
 * keeps its last good result while reads fail; cancelling the caller, as a newer request does, ends the retries.
 * [onFailure] runs after each failed read, before the wait.
 */
internal suspend fun <T : Any> readUntilSuccess(
    onFailure: () -> Unit = {},
    read: suspend () -> T?,
): T {
    var wait = AGENT_SELECTOR_RETRY_MS
    while (true) {
        read()?.let { return it }
        onFailure()
        delay(wait)
        wait = (wait * 2).coerceAtMost(AGENT_SELECTOR_RETRY_MAX_MS)
    }
}

internal const val AGENT_SELECTOR_READ_THROTTLE_MS = 300L
internal const val AGENT_SELECTOR_RETRY_MS = 2_000L
internal const val AGENT_SELECTOR_RETRY_MAX_MS = 30_000L

/**
 * Publishes [read] at once, or after [AGENT_SESSION_REFRESH_MS] when [refresh], and again that long after each request
 * on [changes]. A failed read publishes nothing and is retried with the selector's backoff, or sooner on a request, so
 * the last result stays until a read succeeds.
 */
internal suspend fun <T : Any> agentSessionReads(
    changes: ReceiveChannel<Unit>,
    refresh: Boolean,
    read: suspend () -> T?,
    publish: (T) -> Unit,
) {
    if (refresh) delay(AGENT_SESSION_REFRESH_MS)
    var retry = AGENT_SELECTOR_RETRY_MS
    while (true) {
        val result = read()
        val next =
            if (result != null) {
                publish(result)
                retry = AGENT_SELECTOR_RETRY_MS
                changes.receiveCatching()
            } else {
                withTimeoutOrNull(retry) { changes.receiveCatching() }
                    .also { retry = (retry * 2).coerceAtMost(AGENT_SELECTOR_RETRY_MAX_MS) }
            }
        if (next?.isClosed == true) return
        if (next != null) delay(AGENT_SESSION_REFRESH_MS)
    }
}
