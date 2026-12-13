package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.latestAgentSession
import dev.ipf.whitenoise.android.state.latestAgentTurn
import dev.ipf.whitenoise.android.state.rememberKnownAgents
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Reads the chat's latest activity page and, for each agent on it or already [knownAgents], that agent's latest session
 * and turn, then keeps them current as the page updates and sessions change. A turn's row can sit outside the page.
 */
@Composable
internal fun rememberAgentOverviews(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    knownAgents: List<String>,
): AgentOverviewLoad {
    val account = controller.conversationAccountRef ?: return AgentOverviewLoad(emptyList(), false) {}
    val blocks = appState.runtimeMirrors.blocks
    val group = controller.group.groupIdHex
    val viewer = controller.conversationAccountIdHex
    var attempt by remember(controller) { mutableIntStateOf(0) }
    val history = remember(controller, attempt) { ActivityHistoryWindow() }
    LaunchedEffect(history) {
        history.collect { openLatestAgentActivity(appState, controller, account) }
    }
    val changes = remember(history) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(changes) { observeAgentSessionChanges(controller, account, group, changes) }
    val page = history.page
    val deleted = controller.deletedMessageIds
    val items by produceState<List<AgentItem>?>(null, page, deleted) {
        page?.let { value = withContext(Dispatchers.Default) { agentPageItems(it, deleted) } }
    }
    val allowedItems = items?.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val allowedKnown = knownAgents.filterNot { blocks.isBlockedOrUnresolved(account, it) }
    val senders =
        remember(allowedItems, allowedKnown, viewer) {
            allowedItems
                ?.map { it.agentPubkeyHex }
                .orEmpty()
                .plus(allowedKnown)
                .distinctBy { it.lowercase() }
                .filterNot { it.equals(viewer, ignoreCase = true) }
                .takeIf { allowedItems != null }
        }
    LaunchedEffect(account, senders) {
        if (!senders.isNullOrEmpty()) appState.rememberKnownAgents(account, senders)
    }
    // Re-read when the agents, their sessions or the page change; a newer page cancels the pending read.
    var reads by remember(history) { mutableStateOf<AgentReads?>(null) }
    LaunchedEffect(changes, senders, allowedItems) {
        val agents = senders ?: return@LaunchedEffect
        if (reads != null) delay(AGENT_SESSION_REFRESH_MS)
        reads = appState.readAgentSessions(account, group, agents)
        for (ignored in changes) {
            delay(AGENT_SESSION_REFRESH_MS)
            reads = appState.readAgentSessions(account, group, agents)
        }
    }
    val overviews =
        reads?.let { loaded ->
            allowedItems?.let { pageItems ->
                agentOverviews(
                    loaded.sessions.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) },
                    pageItems,
                    viewer,
                    loaded.turns.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) },
                )
            }
        }
    return AgentOverviewLoad(overviews, history.disconnected) { attempt++ }
}

/** The page's agent items, thread rows included, without deleted, invalidated or expired rows. */
internal fun agentPageItems(
    page: TimelinePageFfi,
    deletedMessageIds: Set<String>,
    nowMillis: Long = System.currentTimeMillis(),
): List<AgentItem> =
    page.messages.mapNotNull { record ->
        val unavailable =
            record.agentItem == null ||
                record.deleted ||
                record.messageIdHex in deletedMessageIds ||
                record.invalidationStatus != null ||
                isRetentionExpiredForSearch(record, nowMillis)
        if (unavailable) null else AgentItemReader.read(TimelineProjector.toAppMessageRecord(record), record)
    }

/** Each agent's latest session and latest turn items. */
internal class AgentReads(
    val sessions: List<AgentItem>,
    val turns: List<AgentItem>,
)

/** Reads each sender's latest usable session and turn on the Marmot I/O dispatcher; a failed read lists none. */
internal suspend fun WhiteNoiseAppState.readAgentSessions(
    account: String,
    group: String,
    senders: List<String>,
): AgentReads =
    runCatchingCancellable {
        marmotIo {
            fun read(record: TimelineMessageRecordFfi?) =
                record?.let {
                    AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it)
                }
            AgentReads(
                sessions = senders.mapNotNull { read(latestAgentSession(account, group, it)) },
                turns = senders.mapNotNull { read(latestAgentTurn(account, group, it)) },
            )
        }
    }.getOrDefault(AgentReads(emptyList(), emptyList()))
