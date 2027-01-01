@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.conversation.forwardEligibilityRefreshDelayMillis
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One chat's agents and each one's latest session and turn, read from MDK. Every agent surface of the open chat (the
 * composer's agent button, Stop, slash commands, model notice and running bar, the activity overview and log, and
 * approval cards) reads from here, so they agree on which agents the chat has and keep the same last good read while
 * a read fails. The reads live with the chat's [controller]: a new chat or account starts empty.
 *
 * The agents are the chat's known agents ([known]: the senders of loaded agent rows, kept while the timeline scrolls,
 * the roster's known agents and the picked target) plus any a surface has met elsewhere, such as on an activity page,
 * without the viewer, blocked or unresolved accounts, or agents outside the verified roster.
 */
@Stable
internal class ConversationAgentSessions(
    val controller: ConversationController,
    private val known: () -> List<String>,
) {
    private val account = controller.conversationAccountRef
    private val group = controller.group.groupIdHex
    private val chatReads = controller.agentTimeline.sessionReads
    private var met by mutableStateOf(emptyList<String>())
    private val requests = Channel<Unit>(Channel.CONFLATED)

    /** Agents with at least one finished read, successful or not, keyed by lowercase key. */
    val attempted: Set<String> get() = chatReads.attempted

    /** The chat's agents, in the order they were found. */
    val agents: List<String> get() = controller.allowedAgents(known() + met)

    /** Each current agent's last successful read, keyed by lowercase key. */
    val reads: Map<String, AgentSelectorRead>
        get() {
            val current = agents.mapTo(HashSet()) { it.lowercase() }
            return chatReads.latest.filterKeys { it in current }
        }

    /** The serial the next read will carry, so a caller can wait for a read that starts after a change it made. */
    val nextSerial: Long get() = chatReads.nextSerial

    /** Each agent's turns met on the screen that its reads may not know, keyed by lowercase key. */
    val metTurns: Map<String, List<AgentItem>> get() = chatReads.met

    /** The turns that are over although their rows still read as open. */
    val overTurns: AgentOverTurns get() = chatReads.over

    /** [agent]'s last successful read, or null before one succeeds or once the agent is no longer one of [agents]. */
    fun read(agent: String): AgentSelectorRead? = reads[agent.lowercase()]

    /** Adds [found] to the chat's agents, for agents a surface found outside the loaded rows and roster. */
    fun see(found: Collection<String>) {
        val known = met.mapTo(HashSet()) { it.lowercase() }
        val new = found.filter { it.lowercase() !in known }.distinctBy { it.lowercase() }
        if (new.isNotEmpty()) met = met + new
    }

    /**
     * Takes what [turns], oldest first, such as those on an activity page, tell about the reads' own, and which turn
     * rows are [gone] from the chat or [expiring]. [orderedTurns] retains MDK's order within the current window.
     * Reads again when one of the turns is open and no read has told about it.
     */
    fun learn(
        turns: List<AgentItem>,
        gone: Set<String>,
        expiring: Map<String, ULong> = emptyMap(),
        orderedTurns: List<AgentItem> = emptyList(),
    ) {
        if (chatReads.learn(turns, gone, expiring, orderedTurns = orderedTurns)) refresh()
    }

    /** Asks for a read of every agent, such as after the viewer changes a setting. */
    fun refresh() {
        requests.trySend(Unit)
    }

    /**
     * Reads the agents until cancelled: once at the start, when the agents or the loaded agent rows change, when the
     * runtime reports a session or turn change in this chat, when a turn of the last reads expires, and on [refresh].
     * Reads are throttled and failed agents retried as [agentSelectorReadLoop] does. A chat without agents waits for
     * one before following runtime changes. The first read waits for the runtime's stream, since only lookups made
     * while it is open are kept. A restart, such as after the screen stops, keeps the last good reads until new ones
     * succeed.
     */
    suspend fun follow() {
        val account = account ?: return
        snapshotFlow { agents.isNotEmpty() }.first { it }
        coroutineScope {
            val opened = CompletableDeferred<Unit>()
            launch { observeAgentSessionChanges(controller, account, group, requests, opened) }
            launch {
                var previousInvalidations = emptySet<String>()
                snapshotFlow { agentRowStamp(controller.agentTimeline.rows) }
                    .collect {
                        val rows = controller.agentTimeline.rows
                        val ordered =
                            rows
                                .filter { it.source.authoritativeOrder != null }
                                .sortedBy { it.source.authoritativeOrder }
                        val invalidated = rows.unusableTurnIds()
                        chatReads.learn(
                            rows.usableTurns(),
                            orderedTurns = ordered.usableTurns(),
                            invalidated = invalidated - previousInvalidations,
                        )
                        previousInvalidations = invalidated
                        requests.trySend(Unit)
                    }
            }
            launch { refreshAtExpiry() }
            launch {
                var present = emptySet<String>()
                snapshotFlow { agents.mapTo(HashSet()) { it.lowercase() } }
                    .distinctUntilChanged()
                    .collect { current ->
                        chatReads.forget(present - current)
                        present = current
                        requests.trySend(Unit)
                    }
            }
            withTimeoutOrNull(AGENT_STREAM_OPEN_WAIT_MS) { opened.await() }
            agentSelectorReadLoop(requests, { agents }, ::readAndPublish)
        }
    }

    /**
     * Reads again when a turn of the last reads expires. MDK can hold its row much longer and reports nothing, while
     * the agent may still work on a turn of another session that only the next read looks for. That includes a turn
     * that expired while its own read was still running, once, since the next read starts after that deadline.
     */
    private suspend fun refreshAtExpiry() {
        snapshotFlow { reads.values.flatMapTo(HashSet()) { it.deadlines } }
            .collectLatest { expiries ->
                var now = System.currentTimeMillis()
                if (expiries.any { it <= unixSecondsNow() }) refresh()
                while (true) {
                    delay(forwardEligibilityRefreshDelayMillis(expiries, now) ?: break)
                    now = System.currentTimeMillis()
                    refresh()
                }
            }
    }

    /**
     * Reads [agent] and publishes what it finds, the session first when nothing is known yet, since looking for a turn
     * can page through the whole chat. False when any of it failed, so the agent is read again.
     */
    private suspend fun readAndPublish(agent: String): Boolean {
        val serial = chatReads.begin()
        val known =
            chatReads.latest[agent.lowercase()]
                ?: controller.readAgentSession(agent).also { chatReads.finish(agent, it) }
                ?: return false
        val read = controller.readAgentSessionAndTurn(agent, known, serial)
        if (chatReads.finish(agent, read)) refresh()
        return read?.serial == serial
    }
}

/** How long the first reads wait for the runtime's change stream before going ahead without it. */
private const val AGENT_STREAM_OPEN_WAIT_MS = 1_000L

/** The chat's agent reads for the surfaces below, from the conversation screen; null outside one. */
internal val LocalConversationAgentSessions = staticCompositionLocalOf<ConversationAgentSessions?> { null }

/** Gives [content] the chat's agent reads from [activity], when there is one. */
@Composable
internal fun ProvideConversationAgentSessions(
    activity: ConversationAgentActivity?,
    content: @Composable () -> Unit,
) = CompositionLocalProvider(LocalConversationAgentSessions provides activity?.sessions, content)

/**
 * The chat's agent reads: the conversation screen's, or, outside one, reads for this caller alone that find agents in
 * the loaded rows and the roster.
 */
@Composable
internal fun rememberConversationAgentSessions(controller: ConversationController): ConversationAgentSessions {
    val provided = LocalConversationAgentSessions.current
    if (provided != null && provided.controller === controller) return provided
    val seen = rememberSeenAgents(controller)
    val roster = rememberUpdatedState(rememberRosterAgents(controller))
    return rememberAgentSessionsOwner(controller) { seen.value + roster.value }
}

/** Starts the chat's agent reads, following them while the screen is started. */
@Composable
internal fun rememberAgentSessionsOwner(
    controller: ConversationController,
    known: () -> List<String>,
): ConversationAgentSessions {
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    val currentKnown = rememberUpdatedState(known)
    val holder = remember(controller, account, group) { ConversationAgentSessions(controller) { currentKnown.value() } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(holder, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            holder.follow()
        }
    }
    return holder
}

/**
 * The senders of agent items in the loaded timeline, kept while the viewport moves past their rows, so an agent seen
 * once stays known for the chat.
 */
@Composable
internal fun rememberSeenAgents(controller: ConversationController): State<List<String>> {
    val timeline = controller.agentTimeline.rows
    val agents = remember(controller) { mutableStateOf(emptyList<String>()) }
    val windowAgents =
        remember(timeline) { timeline.map { row -> row.source.sender } }
    val seen = remember(windowAgents, agents.value) { seenAgents(agents.value, windowAgents) }
    if (seen != agents.value) SideEffect { agents.value = seen }
    // Readers get this composition's agents, so the composer's agent button appears in the frame its rows load.
    return rememberUpdatedState(seen)
}

/** Adds [found] to the chat's agents after this composition. */
@Composable
internal fun ConversationAgentSessions.See(found: Collection<String>) {
    SideEffect { see(found) }
}

/**
 * One loaded agent row's identity, version and whether it still counts, so a new read can follow each change of the
 * loaded rows.
 */
internal data class AgentRowVersion(
    val messageIdHex: String,
    val version: ULong,
    val usable: Boolean,
    val authoritativeOrder: ULong?,
    val expiresAt: ULong?,
)

/** The loaded timeline's agent rows, in order. */
internal fun agentRowStamp(timeline: List<AgentTimelineRow>): List<AgentRowVersion> =
    timeline.map { row ->
        val source = row.source
        AgentRowVersion(
            source.messageId,
            source.item.version,
            source.usable,
            source.authoritativeOrder,
            source.input?.expiresAt,
        )
    }
