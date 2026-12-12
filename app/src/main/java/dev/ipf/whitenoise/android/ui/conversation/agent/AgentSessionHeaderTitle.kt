package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.newestAgentSessionTitle
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentSessionTitlePreferences
import dev.ipf.whitenoise.android.state.latestAgentSession
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.channels.Channel

/**
 * The newest agent session title for the open chat's header, or null while the chat does not show session titles, no
 * agent has posted in the loaded messages, or no session has a title. Each agent's latest session is read through the
 * same paced loop as the composer's agent button and read again when a session changes. Nothing is read while the chat
 * does not show the title. The list of agents keeps every one seen while the chat is open.
 */
@Composable
internal fun rememberAgentSessionHeaderTitle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): String? {
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    val show = appState.agentSessionTitlePreferences.shows(controller.boundAccountRef, group)
    if (account == null || !show) return null
    val viewer = controller.conversationAccountIdHex
    val timeline = controller.timeline
    val known = remember(controller) { mutableStateOf(emptyList<String>()) }
    val deleted = controller.deletedMessageIds
    val window =
        remember(timeline, viewer, deleted) {
            timeline
                .mapNotNull { row -> row.projected?.takeIf { it.hasUsableAgentItem(deleted) }?.sender }
                .distinctBy { it.lowercase() }
                .filterNot { it.equals(viewer, ignoreCase = true) }
        }
    // Agents found earlier stay while a history jump loads a window without them; their sessions are still read.
    val agents = remember(window, known.value) { (known.value + window).distinctBy { it.lowercase() } }
    if (agents != known.value) SideEffect { known.value = agents }
    // No change stream is opened before an agent has posted in the chat.
    return if (agents.isEmpty()) null else rememberNewestSessionTitle(appState, controller, account, group, agents)
}

/** The newest title among [agents]' latest sessions, read again whenever a session in the chat changes. */
@Composable
private fun rememberNewestSessionTitle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    group: String,
    agents: List<String>,
): String? {
    val changes = remember(controller, account, group) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(changes) { observeAgentSessionChanges(controller, account, group, changes) }
    val reads =
        rememberAgentSelectorReads(changes, agents, agents) { agent ->
            appState.readAgentLatestSession(account, group, agent)
        }
    return remember(reads) { newestAgentSessionTitle(reads.values.mapNotNull { it.session }) }
}

/** An agent's latest usable session, or none; the read itself succeeded. */
internal class AgentSessionRead(
    val session: AgentItem?,
)

/** Reads the agent's latest usable session on the Marmot I/O dispatcher; null when the read fails. */
internal suspend fun WhiteNoiseAppState.readAgentLatestSession(
    account: String,
    group: String,
    agent: String,
): AgentSessionRead? =
    runCatchingCancellable {
        marmotIo {
            val record: TimelineMessageRecordFfi? = latestAgentSession(account, group, agent)
            AgentSessionRead(record?.let { AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it) })
        }
    }.getOrNull()

/** True for a loaded agent item that is not deleted or invalidated, as the composer's agent list counts it. */
internal fun TimelineMessageRecordFfi.hasUsableAgentItem(deletedMessageIds: Set<String>): Boolean =
    agentItem != null && !deleted && invalidationStatus == null && messageIdHex !in deletedMessageIds
