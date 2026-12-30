package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.rememberKnownAgents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * Reads the chat's latest activity page and, for each agent on it or already [knownAgents], that agent's latest session
 * and turn from [ConversationAgentSessions], keeping them current as the page updates and sessions change. The page's
 * subscription stays open only while the screen is started, and the last page is kept across a stop. A turn's row can
 * sit outside the page. The overviews stay null until every agent's read has succeeded once; after that a failed read
 * keeps the last overviews while it is retried. [open] opens the page's subscription.
 */
@Composable
internal fun rememberAgentOverviews(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    knownAgents: List<String>,
    open: suspend (account: String) -> ConversationTimelineSubscriptionHandle = { account ->
        openLatestAgentActivity(appState, controller, account)
    },
): AgentOverviewLoad {
    val account = controller.conversationAccountRef ?: return AgentOverviewLoad(emptyList(), false) {}
    val blocks = appState.runtimeMirrors.blocks
    val viewer = controller.conversationAccountIdHex
    var attempt by remember(controller) { mutableIntStateOf(0) }
    val history = remember(controller, attempt) { ActivityHistoryWindow() }
    history.CollectWhileStarted { open(account) }
    var turns by remember(controller) { mutableStateOf(emptyList<AgentItem>()) }
    val items by produceState<List<AgentItem>?>(null, history, controller) {
        val pageItems = AgentOverviewPageItems(controller.agentTimeline::itemFor)
        history.observeOverviewInputs { controller.deletedMessageIds }.collectLatest { (inputs, deleted) ->
            val replacement = withContext(Dispatchers.Default) { pageItems.items(inputs.orEmpty(), deleted) }
            if (inputs != null) value = replacement.also { turns = it.withSeenTurns(turns, deleted) }
        }
    }
    val allowedItems = items?.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val allowedKnown = knownAgents.filterNot { blocks.isBlockedOrUnresolved(account, it) }
    val roster = controller.verifiedAgentRoster()
    val senders =
        remember(allowedItems, allowedKnown, viewer, roster) {
            allowedItems
                ?.map { it.agentPubkeyHex }
                ?.plus(allowedKnown)
                ?.distinctBy { it.lowercase() }
                ?.filter { !it.equals(viewer, ignoreCase = true) && (roster == null || it.lowercase() in roster) }
        }
    LaunchedEffect(account, senders) {
        if (!senders.isNullOrEmpty()) appState.rememberKnownAgents(account, senders)
    }
    val sessions = rememberConversationAgentSessions(controller)
    sessions.See(senders.orEmpty(), turns)
    // Reads kept from an earlier read leave with their agent.
    val current = senders?.mapTo(HashSet()) { it.lowercase() }
    val reads = current?.let { keys -> sessions.reads.filterKeys { it in keys } }
    var ready by remember(history) { mutableStateOf(false) }
    val allRead = current != null && reads != null && reads.keys.containsAll(current)
    if (allRead && !ready) SideEffect { ready = true }
    val overviews =
        reads?.takeIf { ready || allRead }?.let { loaded ->
            agentOverviews(
                loaded.values.mapNotNull { it.session },
                allowedItems.orEmpty(),
                viewer,
                loaded.values.mapNotNull { it.turn },
            )
        }
    return AgentOverviewLoad(overviews, history.disconnected, turns) {
        attempt++
        sessions.refresh()
    }
}

/**
 * This page's turns after those of [seen] that newer messages have pushed off it, oldest first, without any in
 * [deletedMessageIds]. A turn seen to end or to be replaced so stays that way while the agent's reads fail.
 */
internal fun List<AgentItem>.withSeenTurns(
    seen: List<AgentItem>,
    deletedMessageIds: Set<String>,
): List<AgentItem> {
    val onPage = filter { it.body is AgentItemBody.Turn }
    val rows = onPage.mapTo(HashSet()) { it.rowId }
    return seen.takeWhile { it.rowId !in rows }.filterNot { it.rowId in deletedMessageIds } + onPage
}

/** Collects decoder fields for the page's usable agent rows, including thread rows. */
internal fun agentOverviewInputs(
    rows: List<TimelineMessageRecordFfi>,
    nowMillis: Long,
): List<AgentItemReader.Input> =
    rows.mapNotNull { record ->
        val unavailable =
            record.agentItem == null ||
                record.invalidationStatus != null ||
                isRetentionExpiredForSearch(record, nowMillis)
        if (unavailable) null else AgentItemReader.input(record)
    }

/** Decodes the overview after accounting for the controller's local deletion overlay. */
internal fun agentOverviewItems(
    inputs: List<AgentItemReader.Input>,
    deletedMessageIds: Set<String>,
    readItem: (AgentItemReader.Input) -> AgentItem? = AgentItemReader::read,
): List<AgentItem> =
    inputs.mapNotNull { input ->
        if (input.rowId in deletedMessageIds) null else readItem(input)
    }

/** Retains decodes only for usable inputs on the overview's most recent Activity page. */
internal class AgentOverviewPageItems(
    private val readItem: (AgentItemReader.Input) -> AgentItem?,
) {
    private var previous = emptyMap<AgentItemReader.Input, AgentItem?>()

    /** Reuses an exact match and forgets entries removed from the page or hidden by local deletion. */
    fun items(
        inputs: List<AgentItemReader.Input>,
        deletedMessageIds: Set<String>,
    ): List<AgentItem> {
        val current = mutableMapOf<AgentItemReader.Input, AgentItem?>()
        val items =
            agentOverviewItems(inputs, deletedMessageIds) { input ->
                val item = if (input in previous) previous[input] else readItem(input)
                current[input] = item
                item
            }
        previous = current
        return items
    }
}
