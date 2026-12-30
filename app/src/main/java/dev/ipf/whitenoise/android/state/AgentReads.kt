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

/** What the user may do with an agent in one chat, as that agent states it. Only the agent enforces it. */
internal enum class AgentStanding {
    AskAndApprove,
    Ask,
    Approve,
    ViewOnly,

    /** No session that settles it was found nearby in the chat, or the agent's session states no rights. */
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
    private val reports = mutableStateMapOf<Pair<String, String>, AgentLiveness?>()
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
     */
    fun isOffline(agent: AgentDirectoryEntry): Boolean {
        val chats = agent.reportChats()
        val newest = chats.mapNotNull { reports[it] }.maxByOrNull { it.updatedAt }
        return agent.complete && chats.all(reports::containsKey) && newest?.isOffline(nowSecs()) == true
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
     * Reads once in each direct chat what [agent] reports there, and returns whether it is offline. A pair usually has
     * one such chat. More than [MAX_CHATS_PER_AGENT] are not worth the reads, and reading some of them proves nothing.
     */
    suspend fun readOffline(agent: AgentDirectoryEntry): Boolean {
        val chats = agent.reportChats()
        if (chats.size > MAX_CHATS_PER_AGENT) return false
        for (key in chats.filterNot(reports::containsKey)) {
            runCatchingCancellable { gate.withPermit { source.liveness(key.first, key.second) } }
                .onSuccess { reports[key] = it }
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
                ) { nearbySession() }
            val item = session?.let(AgentItemReader::input)?.let(AgentItemReader::read)
            agentStanding((item?.body as? AgentItemBody.Session)?.rights, viewerHex)
        }

    /**
     * The notice is edited where it first stood, so it is searched by its text instead of paged back to. The search
     * also finds longer messages with that word, so without a notice it goes on through at most [AGENT_CHECK_PAGES].
     */
    override suspend fun liveness(
        agentIdHex: String,
        groupIdHex: String,
    ): AgentLiveness? {
        var found: AgentLiveness? = null
        var pages = 0
        var oldest = AgentLiveness.NOTICE_TEXTS.associateWith<String, TimelineMessageRecordFfi?> { null }
        while (found == null && oldest.isNotEmpty() && pages++ < AGENT_CHECK_PAGES) {
            val read =
                oldest.mapValues { (text, row) ->
                    val query =
                        TimelineMessageQueryFfi
                            .page(groupIdHex, text, row?.timelineAt, row?.messageIdHex, null, null, NOTICE_SEARCH_ROWS)
                            .copy(sender = agentIdHex)
                    messageSearchNativeGate.read { appState.marmotIo { timelineMessages(accountRef, query) } }
                }
            found = AgentLiveness.newest(read.values.flatMap { it.messages })
            val unfinished = read.filterValues { it.hasMoreBefore && it.messages.isNotEmpty() }
            oldest = unfinished.mapValues { (_, page) -> page.messages.first() }
        }
        return found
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
    }
}
