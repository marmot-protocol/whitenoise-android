package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentSession
import dev.ipf.whitenoise.android.state.isOpen
import dev.ipf.whitenoise.android.state.lookUpAgent
import dev.ipf.whitenoise.android.state.openSessionName
import dev.ipf.whitenoise.android.state.ownTurn
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * An agent's latest session and turn, and when the newer of the two landed. [stamp] holds the loaded agent rows when
 * the read began, and [serial] orders reads, so a caller can tell whether a read is as new as the loaded rows or as a
 * change it made. A read that has yet to look for the turn everywhere has neither.
 */
internal class AgentSelectorRead(
    val session: AgentItem?,
    val turn: AgentItem?,
    val activity: ULong,
    /** The session row when it settles requests, so a model confirmation outside the loaded rows still lands. */
    val settlementRow: TimelineMessageRecordFfi? = null,
    val stamp: List<AgentRowVersion> = emptyList(),
    val serial: Long = 0L,
) {
    /** The name of the [session] the agent's surfaces show, or null without one. [turn] can be another session's. */
    val shownSession: String? get() = session?.session?.takeIf(String::isNotBlank)

    /** This read with a newer copy of its turn among [seen], or null when there is none. */
    fun withNewerTurn(seen: List<AgentItem>): AgentSelectorRead? {
        val known = turn ?: return null
        val newer = seen.firstOrNull { it.rowId == known.rowId && it.version > known.version }
        return newer?.let { AgentSelectorRead(session, it, activity, settlementRow, stamp, serial) }
    }
}

/**
 * The open chat's last agent reads. They live with the chat's controller, so the reads made before the chat shows are
 * there for its first frame, and a screen rebuilt for the same chat keeps the last good ones until new ones succeed.
 */
@Stable
internal class AgentSessionReads {
    /** Each agent's last successful read, keyed by lowercase key. */
    var latest by mutableStateOf(emptyMap<String, AgentSelectorRead>())
        private set

    /** Agents with at least one finished read, successful or not, keyed by lowercase key. */
    var attempted by mutableStateOf(emptySet<String>())
        private set

    /** The serial the next read will carry. */
    var nextSerial = 1L
        private set

    /** Whether the chat still waits for its first reads, which keeps its composer back. */
    var opening by mutableStateOf(false)
        private set

    /** Lowercase keys of the agents the composer lists before they are read, while the chat opens, else null. */
    private var expected by mutableStateOf<Set<String>?>(null)

    /**
     * Whether the composer lists [agent]. One that only the chat's first page makes known is not listed until it is
     * read, so that its first entry already has its model.
     */
    fun lists(agent: String): Boolean {
        val key = agent.lowercase()
        return expected?.contains(key) != false || key in attempted
    }

    /** Lists [agents] while the chat opens, because its composer waits for their reads. */
    fun expect(agents: List<String>) {
        expected = expected?.plus(agents.map { it.lowercase() })
    }

    /**
     * Runs the chat's first [read], [opening] until it ends or [budgetMillis] have passed. A longer read goes on and
     * fills the composer in, and one that has nothing to wait for ends before a frame can see it. Until [openPage]
     * ends, the composer lists other agents only once they are read.
     */
    suspend fun open(
        budgetMillis: Long,
        read: suspend () -> Unit,
    ) {
        opening = true
        expected = emptySet()
        runReleasing(budgetMillis, { opening = false }, read)
    }

    /**
     * Waits for [page], which finds the agents that only the chat's first page makes known, then runs [read] on them.
     * They stay out of the composer until it ends or [budgetMillis] have passed.
     */
    suspend fun openPage(
        budgetMillis: Long,
        page: suspend () -> List<String>,
        read: suspend (List<String>) -> Unit,
    ) {
        try {
            val found = page()
            runReleasing(budgetMillis, { expected = null }) { read(found) }
        } finally {
            expected = null
        }
    }

    /**
     * Whether a running session may lie further back than the finished or unnamed [session] item, because no read that
     * looks everywhere has succeeded yet. If one does, the send check refuses New session for that item.
     */
    fun mayHideRunningSession(session: AgentItem): Boolean =
        session.body is AgentItemBody.Session &&
            !session.sessionCanSend &&
            latest[session.agentPubkeyHex.lowercase()]?.serial == 0L

    /** Starts a read and returns its serial. */
    fun begin(): Long = nextSerial++

    /** Publishes [agent]'s finished [read] on its own, or keeps the last good one when it failed and [read] is null. */
    fun finish(
        agent: String,
        read: AgentSelectorRead?,
    ) {
        val key = agent.lowercase()
        if (read != null) latest = latest + (key to read)
        if (key !in attempted) attempted = attempted + key
    }

    /**
     * Updates the turns of the last reads from [seen], turns met elsewhere. One seen to end stays ended once its row
     * leaves the loaded rows or the page, also while the next read fails.
     */
    fun learn(seen: List<AgentItem>) {
        val newer = latest.mapNotNull { (agent, read) -> read.withNewerTurn(seen)?.let { agent to it } }
        if (newer.isNotEmpty()) latest = latest + newer
    }

    /** Drops the reads of [agents], lowercase keys of agents that left the chat, so a returning one starts afresh. */
    fun forget(agents: Set<String>) {
        if (agents.any { it in latest }) latest = latest - agents
    }
}

/** Runs [read] to its end, and [release] once it has ended, was cancelled or has taken [budgetMillis]. */
private suspend fun runReleasing(
    budgetMillis: Long,
    release: () -> Unit,
    read: suspend () -> Unit,
) {
    try {
        coroutineScope {
            val reading = launch(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { read() } }
            if (reading.isActive) withTimeoutOrNull(budgetMillis) { reading.join() }
            release()
        }
    } finally {
        release()
    }
}

/**
 * Reads [agent]'s current session, with its [shownTurn] among the messages passed on the way to it. A session's own
 * turns are newer than its row, so this is enough to show the agent. Unlike [readAgentSessionAndTurn] it never pages
 * through the rest of the chat for a turn that may not exist, nor far behind a finished session for a running one,
 * since the opening composer waits for it. Null when the read fails.
 */
internal suspend fun ConversationController.readAgentSession(agent: String): AgentSelectorRead? =
    lookUpAgentRows(agent) {
        resuming {
            val session = currentSession(nearby = true)
            val own = session?.openSessionName?.let { newestSoFar(AGENT_TURN_ITEM, it) }
            selectorRead(session, shownTurn(own) { newestSoFar(AGENT_TURN_ITEM) })
        }
    }

/**
 * Reads [agent]'s current session and its [shownTurn], looking through the whole chat when needed, as read [serial].
 * For the session's own turn it looks no further back than the session's row.
 * Null when the session read fails. When only the turn read fails the result has the new session with the turn, stamp
 * and serial of [previous], so callers that wait for this read keep waiting.
 */
internal suspend fun ConversationController.readAgentSessionAndTurn(
    agent: String,
    previous: AgentSelectorRead,
    serial: Long,
): AgentSelectorRead? {
    val stamp = agentRowStamp(agentTimeline.rows)
    return lookUpAgentRows(agent) {
        val session = currentSession()
        runCatchingCancellable { shownTurn(session?.let { row -> ownTurn(row) }) { newest(AGENT_TURN_ITEM) } }.fold(
            onSuccess = { selectorRead(session, it, stamp, serial) },
            onFailure = {
                val read = selectorRead(session, turn = null)
                val activity = maxOf(read.activity, previous.activity)
                AgentSelectorRead(
                    read.session,
                    previous.turn,
                    activity,
                    read.settlementRow,
                    previous.stamp,
                    previous.serial,
                )
            },
        )
    }
}

/**
 * The turn to show with an agent's session: the session's [own] newest one while both are open, so that a newer turn of
 * another session does not hide it, else the agent's [newest] turn, which can belong to a session without a row.
 */
private fun shownTurn(
    own: TimelineMessageRecordFfi?,
    newest: () -> TimelineMessageRecordFfi?,
): TimelineMessageRecordFfi? = own?.takeIf { it.agentItem?.isOpen == true } ?: newest()

/** Runs [read] over the chat's history off the main thread; null when it fails or the chat has no account. */
internal suspend fun <T : Any> ConversationController.lookUpAgentRows(
    agent: String,
    read: AgentRowLookup.Look.() -> T,
): T? {
    val account = conversationAccountRef ?: return null
    return runCatchingCancellable {
        appState.marmotIo { appState.lookUpAgent(this, account, group.groupIdHex, agent, read) }
    }.getOrNull()
}

/** Decodes the rows a look found into the read the agent surfaces show. */
private fun ConversationController.selectorRead(
    session: TimelineMessageRecordFfi?,
    turn: TimelineMessageRecordFfi?,
    stamp: List<AgentRowVersion> = emptyList(),
    serial: Long = 0L,
) = AgentSelectorRead(
    session = session?.let(agentTimeline::itemFor),
    turn = turn?.let(agentTimeline::latestTurnItemFor),
    activity = maxOf(session?.timelineAt ?: 0u, turn?.timelineAt ?: 0u),
    settlementRow = session?.takeIf { !it.agentItem?.settles.isNullOrEmpty() },
    stamp = stamp,
    serial = serial,
)
