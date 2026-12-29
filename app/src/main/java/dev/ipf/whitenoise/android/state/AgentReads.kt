package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** What the user may do with an agent in one chat, as that agent states it. Only the agent enforces it. */
internal enum class AgentStanding {
    AskAndApprove,
    Ask,
    Approve,
    ViewOnly,

    /** The agent has no open session nearby in the chat, or its session states no rights. */
    NotReported,
}

/** What [rights] let [viewerHex] do. Rights the agent does not state are never read as a permission. */
internal fun agentStanding(
    rights: AgentSessionRights?,
    viewerHex: String,
): AgentStanding {
    if (rights == null) return AgentStanding.NotReported
    val asks = rights.prompt.includes(viewerHex)
    val approves = rights.approve.includes(viewerHex)
    return when {
        asks && approves -> AgentStanding.AskAndApprove
        asks -> AgentStanding.Ask
        approves -> AgentStanding.Approve
        else -> AgentStanding.ViewOnly
    }
}

/** The one thing worth saying about an agent beside its number of chats. */
internal enum class AgentSummary { Offline, CanAsk, ViewOnly, Unknown }

/** Where an agent's standing and reports are read from. */
internal interface AgentReadSource {
    /** What the agent's open session in this chat lets the user do. */
    suspend fun standing(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding

    /** The agent's last status notice in this chat, or null when there is none. */
    suspend fun liveness(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentLiveness?
}

/**
 * What an open screen has read about the agents it shows. It lives as long as that screen, so nothing here outlasts it.
 * Each row starts its own reads and leaving the row cancels them. At most [MAX_PARALLEL_READS] run at once.
 */
internal class AgentReads(
    private val source: AgentReadSource,
    private val nowSecs: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
) {
    private val gate = Semaphore(MAX_PARALLEL_READS)
    private val standings = mutableStateMapOf<Pair<String, String>, AgentStanding>()
    private val offline = mutableStateMapOf<Pair<String, String>, Boolean>()

    /** The standing read so far, or null before that and when the read failed. */
    fun standing(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding? = standings[agentIdHex to groupIdHex]

    /** Whether [agent] last said that it is offline; false as long as nothing says so. */
    fun isOffline(agent: AgentDirectoryEntry): Boolean {
        val chat = agent.directChat ?: return false
        return offline[agent.accountIdHex to chat.group.groupIdHex] == true
    }

    /** Reads the standing in one chat once. */
    suspend fun readStanding(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding? {
        val key = agentIdHex to groupIdHex
        return standings[key]
            ?: runCatchingCancellable { gate.withPermit { source.standing(agentIdHex, groupIdHex) } }
                .getOrNull()
                ?.also { standings[key] = it }
    }

    /** Reads once whether [agent] reports itself offline in the chat it shares with the user alone. */
    suspend fun readOffline(agent: AgentDirectoryEntry): Boolean {
        val group = agent.directChat?.group?.groupIdHex ?: return false
        val key = agent.accountIdHex to group
        return offline[key]
            ?: runCatchingCancellable { gate.withPermit { source.liveness(agent.accountIdHex, group) } }
                .map { it?.isOffline(nowSecs()) == true }
                .onSuccess { offline[key] = it }
                .getOrDefault(false)
    }

    /**
     * What to say about [agent] in a list. It reads the chat with the user alone first, then at most
     * [MAX_CHATS_PER_AGENT] in all, and stops at the first chat where the user may ask. "View only" needs every chat of
     * the agent to say so.
     */
    suspend fun summary(agent: AgentDirectoryEntry): AgentSummary {
        if (readOffline(agent)) return AgentSummary.Offline
        val direct = agent.directChat?.group?.groupIdHex
        val chats = (listOfNotNull(direct) + agent.chatIds).distinct()
        val read =
            chats.take(MAX_CHATS_PER_AGENT).map { group ->
                val standing = readStanding(agent.accountIdHex, group)
                if (standing == AgentStanding.AskAndApprove || standing == AgentStanding.Ask) return AgentSummary.CanAsk
                standing
            }
        val viewOnly = read.size == chats.size && read.all { it == AgentStanding.ViewOnly }
        return if (viewOnly) AgentSummary.ViewOnly else AgentSummary.Unknown
    }

    companion object {
        const val MAX_PARALLEL_READS = 2
        const val MAX_CHATS_PER_AGENT = 4
        private const val MILLIS_PER_SECOND = 1_000L
    }
}

/** Reads from MDK's timeline of [accountRef], as [viewerHex]. */
internal class TimelineAgentReadSource(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String,
    private val viewerHex: String,
) : AgentReadSource {
    /** A lookup of its own, so listing many chats never drops the history an open chat keeps. */
    override suspend fun standing(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding =
        appState.marmotIo {
            val native = this
            val caller = currentCoroutineContext()
            val session =
                AgentRowLookup(groupIdHex, agentIdHex).look(
                    read = { query ->
                        caller.ensureActive()
                        native.timelineMessages(accountRef, query)
                    },
                ) { newest(AGENT_SESSION_ITEM, openOnly = true, nearby = true) }
            val item = session?.let(AgentItemReader::input)?.let(AgentItemReader::read)
            agentStanding((item?.body as? AgentItemBody.Session)?.rights, viewerHex)
        }

    /** The notice is edited where it first stood, so it is searched by its text instead of paged back to. */
    override suspend fun liveness(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentLiveness? =
        AgentLiveness.newest(
            AgentLiveness.NOTICE_TEXTS.flatMap { text ->
                val query =
                    TimelineMessageQueryFfi
                        .page(groupIdHex, text, null, null, null, null, NOTICE_SEARCH_ROWS)
                        .copy(sender = agentIdHex)
                messageSearchNativeGate.read { appState.marmotIo { timelineMessages(accountRef, query) } }.messages
            },
        )

    private companion object {
        const val NOTICE_SEARCH_ROWS = 100u
    }
}
