package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isUsableAgentItem
import dev.ipf.whitenoise.android.state.latestAgentTurn
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.rememberTimelineDerived
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * Every turn Stop can interrupt, most recent first, or none when the viewer cannot send controls. Each agent counts
 * only its latest turn in [items], which are in timeline order, oldest first; of those, only the open ones remain.
 */
internal fun composerStopTurns(
    items: List<AgentItem>,
    canSendControls: Boolean,
): List<AgentItem> =
    items
        .takeIf { canSendControls }
        ?.asReversed()
        ?.filter { it.body is AgentItemBody.Turn }
        ?.distinctBy { it.agentPubkeyHex.lowercase() }
        ?.filter { it.state.isOpen }
        .orEmpty()

/**
 * Each agent's turns for Stop. An agent's [latest] turn read from MDK, in timeline order, replaces its window turns,
 * since a turn's row stays where its first event landed and the window may show older history. The window's copy of
 * the same row wins when its version is higher. A read turn older than one of its agent's window turns is stale, kept
 * from an earlier read while the next one fails, so that agent keeps its window turns too. Agents not yet read keep
 * their window turns, placed first.
 */
internal fun mergeAgentTurns(
    window: List<AgentItem>,
    latest: List<AgentItem>,
): List<AgentItem> {
    val order = compareBy<AgentItem>({ it.timelineAt }, { it.rowId })
    val fresh =
        latest.filter { turn ->
            window.none { it.agentPubkeyHex.equals(turn.agentPubkeyHex, true) && order.compare(it, turn) > 0 }
        }
    val readAgents = fresh.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() }
    val windowRows = window.associateBy { it.rowId }
    val unread = window.filterNot { it.agentPubkeyHex.lowercase() in readAgents }
    return unread + fresh.map { turn -> windowRows[turn.rowId]?.takeIf { it.version > turn.version } ?: turn }
}

/**
 * The turns of agents working now, most recent first, from the chat's loaded timeline and the latest turn of each
 * agent seen there or known in the roster, which can sit outside that window.
 */
@Composable
internal fun rememberWorkingAgentTurns(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): List<AgentItem> {
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    val rawWindowTurns =
        rememberTimelineDerived(controller) { timeline ->
            timeline.mapNotNull { row ->
                row
                    .takeIf { it.projected?.isUsableAgentItem("turn") == true }
                    ?.let { AgentItemReader.read(it.record, it.projected) }
            }
        }
    val windowTurns = rawWindowTurns.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val seenAgents = remember(controller) { mutableStateOf(emptySet<String>()) }
    val windowAgents = remember(windowTurns) { windowTurns.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() } }
    if (!seenAgents.value.containsAll(windowAgents)) SideEffect { seenAgents.value += windowAgents }
    val rosterAgents = rememberRosterAgents(controller).map { it.lowercase() }
    val allowedAgents =
        (seenAgents.value + windowAgents + rosterAgents).filterNot { blocks.isBlockedOrUnresolved(account, it) }.toSet()
    val latestTurns by rememberLatestAgentTurns(controller, appState, allowedAgents)
    // Turns kept from an earlier read leave with their agent.
    val allowedLatest = latestTurns.filter { it.agentPubkeyHex.lowercase() in allowedAgents }
    val canSendControls = controller.canSendMessages && !controller.group.pendingConfirmation
    return rememberEqualInstance(composerStopTurns(mergeAgentTurns(windowTurns, allowedLatest), canSendControls))
}

/**
 * Stop for the composer while exactly one agent works. With several, [AgentRunningBar] names each and offers its own
 * Stop, so the disc does not guess. It sends the turn line's interrupt through the same retained request progress, so
 * the turn line and the composer read Stopping together.
 */
@Composable
internal fun rememberComposerStopAction(
    turns: List<AgentItem>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ComposerStopAction? {
    val turn = turns.singleOrNull() ?: return null
    val progress = rememberAgentRequestProgress(controller)
    val sender = rememberAgentRequestSender(turn, controller, appState, progress)
    val stopWords = stringResource(R.string.agent_turn_stop)
    return sender.composerStopAction(
        appState.displayNameForAccount(controller.conversationAccountRef, turn.agentPubkeyHex),
        stopWords,
    )
}

/** The composer shares the turn row’s guard, including its retry after an unanswered interrupt. */
internal fun AgentRequestSender.composerStopAction(
    name: String,
    stopWords: String,
): ComposerStopAction =
    ComposerStopAction(
        agentName = name,
        stopping = status != AgentRequestStatus.Idle,
        noResponse = noResponse,
        onStop = { send(AgentRequest.Interrupt(words = stopWords)) },
    )

/**
 * Each of [agents]' latest turn read from MDK in timeline order, a moment after the last timeline change. The timeline
 * is observed here rather than read by the caller, so a new message does not recompose the composer. A failed read
 * keeps the last turns read and is retried.
 */
@Composable
private fun rememberLatestAgentTurns(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    agents: Set<String>,
): State<List<AgentItem>> =
    // Keyed so another chat's turns, kept while a read fails, never carry over.
    key(controller) {
        produceState(emptyList(), controller, agents) {
            // A chat without agents has no turn to read, so a timeline change does not hop to the native queue.
            if (agents.isEmpty()) {
                value = emptyList()
                return@produceState
            }
            snapshotFlow { controller.timeline }.collectLatest {
                delay(LATEST_TURN_DEBOUNCE_MS)
                val account = controller.conversationAccountRef ?: return@collectLatest
                val group = controller.group.groupIdHex
                value =
                    readUntilSuccess {
                        runCatchingCancellable {
                            appState.marmotIo {
                                agents
                                    .mapNotNull { agent -> latestAgentTurn(account, group, agent) }
                                    .sortedWith(compareBy({ it.timelineAt }, { it.messageIdHex }))
                                    .mapNotNull { AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it) }
                            }
                        }.getOrNull()
                    }
            }
        }
    }

private const val LATEST_TURN_DEBOUNCE_MS = 300L
