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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * One chat's agents and each one's latest session and turn, read from MDK. Every agent surface of the open chat (the
 * composer's agent button, Stop, slash commands, model notice and running bar, the activity overview and log, and
 * approval cards) reads from here, so they agree on which agents the chat has and keep the same last good read while
 * a read fails. Nothing is stored beyond the open chat: a new chat or account starts empty.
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
    private var met by mutableStateOf(emptyList<String>())
    private var latest by mutableStateOf(emptyMap<String, AgentSelectorRead>())
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private var lastSerial = 0L

    /** Agents with at least one finished read, successful or not, keyed by lowercase key. */
    var attempted by mutableStateOf(emptySet<String>())
        private set

    /** The chat's agents, in the order they were found. */
    val agents: List<String>
        get() {
            val viewer = controller.conversationAccountIdHex
            val blocks = controller.appState.runtimeMirrors.blocks
            val roster = controller.verifiedAgentRoster()
            return (known() + met)
                .distinctBy { it.lowercase() }
                .filter { roster == null || it.lowercase() in roster }
                .filterNot { it.equals(viewer, ignoreCase = true) || blocks.isBlockedOrUnresolved(account, it) }
        }

    /** Each current agent's last successful read, keyed by lowercase key. */
    val reads: Map<String, AgentSelectorRead>
        get() {
            val current = agents.mapTo(HashSet()) { it.lowercase() }
            return latest.filterKeys { it in current }
        }

    /** The serial the next read will carry, so a caller can wait for a read that starts after a change it made. */
    val nextSerial: Long get() = lastSerial + 1

    /** [agent]'s last successful read, or null before one succeeds or once the agent is no longer one of [agents]. */
    fun read(agent: String): AgentSelectorRead? = reads[agent.lowercase()]

    /** Adds [found] to the chat's agents, for agents a surface found outside the loaded rows and roster. */
    fun see(found: Collection<String>) {
        val known = met.mapTo(HashSet()) { it.lowercase() }
        val new = found.filter { it.lowercase() !in known }.distinctBy { it.lowercase() }
        if (new.isNotEmpty()) met = met + new
    }

    /** Asks for a read of every agent, such as after the viewer changes a setting. */
    fun refresh() {
        requests.trySend(Unit)
    }

    /**
     * Reads the agents until cancelled: once at the start, when the agents or the loaded agent rows change, when the
     * runtime reports a session or turn change in this chat, and on [refresh]. Reads are throttled and failed agents
     * retried as [agentSelectorReadLoop] does. A chat without agents waits for one before following runtime changes.
     * A restart, such as after the screen stops, keeps the last good reads until new ones succeed.
     */
    suspend fun follow() {
        val account = account ?: return
        val appState = controller.appState
        snapshotFlow { agents.isNotEmpty() }.first { it }
        coroutineScope {
            launch { observeAgentSessionChanges(controller, account, group, requests) }
            launch {
                snapshotFlow { controller.timeline }
                    .map(::agentRowStamp)
                    .flowOn(Dispatchers.Default)
                    .distinctUntilChanged()
                    .collect { requests.trySend(Unit) }
            }
            launch {
                snapshotFlow { agents.mapTo(HashSet()) { it.lowercase() } }
                    .distinctUntilChanged()
                    .collect { requests.trySend(Unit) }
            }
            val tried = HashSet<String>()
            agentSelectorReadLoop(
                triggers = requests,
                agents = { agents },
                read = { agent ->
                    val stamp = agentRowStamp(controller.timeline)
                    val serial = ++lastSerial
                    tried += agent.lowercase()
                    appState.readAgentSelectorSession(account, group, agent)?.from(stamp, serial)
                },
                initial = latest,
            ) { results ->
                latest = results
                if (!attempted.containsAll(tried)) attempted = attempted + tried
            }
        }
    }
}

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
    val timeline = controller.timeline
    val agents = remember(controller) { mutableStateOf(emptyList<String>()) }
    val windowAgents =
        remember(timeline) { timeline.mapNotNull { row -> row.projected?.takeIf { it.agentItem != null }?.sender } }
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
 * An agent's latest session and turn, and when the newer of the two landed. [stamp] holds the loaded agent rows when
 * the read began, and [serial] orders reads, so a caller can tell whether a read is as new as the loaded rows or as a
 * change it made.
 */
internal class AgentSelectorRead(
    val session: AgentItem?,
    val turn: AgentItem?,
    val activity: ULong,
    /** The session row when it settles requests, so a model confirmation outside the loaded rows still lands. */
    val settlementRow: TimelineMessageRecordFfi? = null,
    val stamp: List<AgentRowVersion> = emptyList(),
    val serial: Long = 0L,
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

/** One loaded agent row's identity and version, so a read can tell whether the loaded rows changed since it began. */
internal data class AgentRowVersion(
    val messageIdHex: String,
    val version: ULong,
    val deleted: Boolean,
)

/** The loaded timeline's agent rows, in order. */
internal fun agentRowStamp(timeline: List<TimelineMessage>): List<AgentRowVersion> =
    timeline.mapNotNull { row ->
        val record = row.projected ?: return@mapNotNull null
        val item = record.agentItem ?: return@mapNotNull null
        AgentRowVersion(record.messageIdHex, item.version, record.deleted)
    }

private fun AgentSelectorRead.from(
    stamp: List<AgentRowVersion>,
    serial: Long,
) = AgentSelectorRead(session, turn, activity, settlementRow, stamp, serial)
