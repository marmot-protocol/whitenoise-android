package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.latestAgentSession
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The overview while it loads: [overviews] stays null until the latest page and every agent's session have been read,
 * then lists each agent that has a session, possibly none.
 */
@Immutable
internal data class AgentOverviewLoad(
    val overviews: List<AgentOverview>?,
    val disconnected: Boolean,
    val onRetry: () -> Unit,
)

/**
 * Reads the chat's latest activity page and, for each agent with items on it, that agent's latest session, then keeps
 * both current as the page updates and sessions change.
 */
@Composable
internal fun rememberAgentOverviews(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): AgentOverviewLoad {
    val account = controller.conversationAccountRef ?: return AgentOverviewLoad(emptyList(), false) {}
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
    val senders =
        remember(items, viewer) {
            items?.map { it.agentPubkeyHex }?.distinct()?.filterNot { it.equals(viewer, ignoreCase = true) }
        }
    // Sessions are re-read when the agents on the page or their sessions change, not on every item update.
    var sessions by remember(history) { mutableStateOf<List<AgentItem>?>(null) }
    LaunchedEffect(changes, senders) {
        val agents = senders ?: return@LaunchedEffect
        sessions = appState.readAgentSessions(account, group, agents)
        for (ignored in changes) {
            delay(AGENT_SESSION_REFRESH_MS)
            sessions = appState.readAgentSessions(account, group, agents)
        }
    }
    val overviews =
        remember(sessions, items, viewer) {
            val loaded = sessions ?: return@remember null
            agentOverviews(loaded, items ?: return@remember null, viewer)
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

/** Reads each sender's latest usable session item on the Marmot I/O dispatcher; a failed read lists none. */
private suspend fun WhiteNoiseAppState.readAgentSessions(
    account: String,
    group: String,
    senders: List<String>,
): List<AgentItem> =
    runCatchingCancellable {
        marmotIo {
            senders.mapNotNull { agent ->
                latestAgentSession(account, group, agent)?.let {
                    AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it)
                }
            }
        }
    }.getOrDefault(emptyList())
