package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/** What the user may do with an agent in one chat, as that agent states it. Only the agent enforces it. */
internal enum class AgentStanding {
    AskAndApprove,
    Ask,
    Approve,
    ViewOnly,

    /** The agent never named a session in the chat, or its session states no rights. */
    NotReported,

    /** The agent may have stated rights further back than the chat was read. */
    Unsettled,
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

    /** The agent's last status notice in this chat, or null when there is none. Fails while a newer one may exist. */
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
    private val reports = mutableStateMapOf<Pair<String, String>, Report?>()
    private var failedStandings by mutableStateOf(emptySet<Pair<String, String>>())

    /** Changes when [retryFailed] starts, so what a screen reads besides standings can start again too. */
    var attempt by mutableIntStateOf(0)
        private set

    /** The standing read so far, or null before that and when the read failed. */
    fun standing(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding? = standings[agentIdHex to groupIdHex]

    /** Whether the last read of the standing in one chat failed. */
    fun standingFailed(
        agentIdHex: String,
        groupIdHex: String,
    ): Boolean = agentIdHex to groupIdHex in failedStandings

    /** Reads every standing again that could not be read, whether or not its row is on screen. */
    suspend fun retryFailed() {
        val failed = failedStandings
        failedStandings = emptySet()
        attempt++
        coroutineScope {
            for ((agentIdHex, groupIdHex) in failed) launch { readStanding(agentIdHex, groupIdHex) }
        }
    }

    /**
     * Whether [agent] last said that it is offline, in whichever direct chat it said so. It is false as long as nothing
     * says so and while one of those chats is unread or may not be known yet, because that one can hold a newer report.
     * With more than [MAX_CHATS_PER_AGENT] chats it is false too, because [readOffline] no longer reads them then.
     * A report is judged when it is read. Later the agent may have sent another one, so its age says nothing then.
     */
    fun isOffline(agent: AgentDirectoryEntry): Boolean {
        val chats = agent.reportChats()
        val newest = chats.mapNotNull { reports[it] }.maxByOrNull { it.updatedAt }
        val current = chats.size <= MAX_CHATS_PER_AGENT && chats.all(reports::containsKey)
        return agent.complete && current && newest?.offline == true
    }

    /** Reads the standing in one chat once. */
    suspend fun readStanding(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding? {
        val key = agentIdHex to groupIdHex
        return standings[key]
            ?: runCatchingCancellable { gate.withPermit { source.standing(agentIdHex, groupIdHex) } }
                .onSuccess {
                    standings[key] = it
                    failedStandings -= key
                }.onFailure { failedStandings += key }
                .getOrNull()
    }

    /**
     * Reads in each direct chat what [agent] reports there now, and returns whether it is offline. A pair usually has
     * one such chat. A chat that cannot be read again counts as unread. More than [MAX_CHATS_PER_AGENT] are not worth
     * the reads, and reading some of them proves nothing.
     */
    suspend fun readOffline(agent: AgentDirectoryEntry): Boolean {
        val chats = agent.reportChats()
        if (chats.size > MAX_CHATS_PER_AGENT) return false
        for (key in chats) {
            runCatchingCancellable { gate.withPermit { source.liveness(key.first, key.second) } }
                .onSuccess { reports[key] = it?.run { Report(updatedAt, isOffline(nowSecs())) } }
                .onFailure { reports -= key }
        }
        return isOffline(agent)
    }

    /** Every direct chat of an agent, where it can report its state. */
    private fun AgentDirectoryEntry.reportChats() = directChatIds.map { accountIdHex to it }

    /**
     * What to say about [agent] in a list. It reads the direct chats first, then at most
     * [MAX_CHATS_PER_AGENT] in all, and stops at the first chat where the user may ask. "View only" needs every chat of
     * the agent to say so.
     */
    suspend fun summary(agent: AgentDirectoryEntry): AgentSummary {
        if (readOffline(agent)) return AgentSummary.Offline
        val chats = (agent.directChatIds + agent.chatIds).distinct()
        val read =
            chats.take(MAX_CHATS_PER_AGENT).map { group ->
                val standing = readStanding(agent.accountIdHex, group)
                if (standing == AgentStanding.AskAndApprove || standing == AgentStanding.Ask) return AgentSummary.CanAsk
                standing
            }
        val viewOnly = agent.complete && read.size == chats.size && read.all { it == AgentStanding.ViewOnly }
        return if (viewOnly) AgentSummary.ViewOnly else AgentSummary.Unknown
    }

    /** When an agent reported its state, and whether that meant offline at the time it was read. */
    private data class Report(
        val updatedAt: Long,
        val offline: Boolean,
    )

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
    /** The direct chats where the search for a notice did not reach its end, by agent. More messages only add to it. */
    private val endless: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    /** A lookup of its own, so listing many chats never drops the history an open chat keeps. */
    override suspend fun standing(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentStanding =
        appState.marmotIo {
            val native = this
            val caller = currentCoroutineContext()
            AgentRowLookup(groupIdHex, agentIdHex).look(
                read = { query ->
                    caller.ensureActive()
                    native.timelineMessages(accountRef, query)
                },
            ) {
                val session = nearbySession()
                val item = session?.let(AgentItemReader::input)?.let(AgentItemReader::read)
                val rights = (item?.body as? AgentItemBody.Session)?.rights
                if (session == null && !complete) AgentStanding.Unsettled else agentStanding(rights, viewerHex)
            }
        }

    /**
     * The notice is edited where it first stood, so it is searched by its text instead of paged back to. The search
     * also finds longer messages with that word. An agent can have several notices, and any of them may be the one it
     * edited last, so the state is only known once the searches for both words are done. A search that is not done
     * after [AGENT_CHECK_PAGES] fails like any other read, and is not started again while the screen is open.
     */
    override suspend fun liveness(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentLiveness? {
        val chat = agentIdHex to groupIdHex
        check(chat !in endless) { TOO_MANY_MATCHES }
        val reports = mutableListOf<AgentLiveness>()
        val open = AgentLiveness.NOTICE_TEXTS.associateWithTo(HashMap<String, TimelineMessageRecordFfi?>()) { null }
        repeat(AGENT_CHECK_PAGES) {
            for ((text, row) in open.toMap()) {
                val query =
                    TimelineMessageQueryFfi
                        .page(groupIdHex, text, row?.timelineAt, row?.messageIdHex, null, null, NOTICE_SEARCH_ROWS)
                        .copy(sender = agentIdHex)
                val page =
                    messageSearchNativeGate.read { appState.marmotIo { timelineMessages(accountRef, query) } }
                AgentLiveness.newest(page.messages)?.let(reports::add)
                val oldest = page.messages.firstOrNull()?.takeIf { page.hasMoreBefore }
                if (oldest == null) open -= text else open[text] = oldest
            }
        }
        if (open.isNotEmpty()) endless += chat
        check(open.isEmpty()) { TOO_MANY_MATCHES }
        return reports.maxByOrNull { it.updatedAt }
    }

    /**
     * The same choice as [currentSession], which can also be a row from before the agent named a session. That one can
     * read a whole history, and this one is asked for many chats, so a chat without any session row nearby is left at
     * that. A finished row counts only when the whole history is known, because an open session further back may have
     * other rights.
     */
    private fun AgentRowLookup.Look.nearbySession(): TimelineMessageRecordFfi? =
        newest(AGENT_SESSION_ITEM, openOnly = true, nearby = true)
            ?: if (complete) newest(AGENT_SESSION_ITEM, nearby = true) else null

    private companion object {
        const val NOTICE_SEARCH_ROWS = 100u
        const val TOO_MANY_MATCHES = "A notice that was edited later may be further back"
    }
}
