@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.AGENT_RECENT_SETTLEMENTS
import dev.ipf.whitenoise.android.state.AGENT_SETTLEMENT_KINDS
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.agentModelSettlements
import dev.ipf.whitenoise.android.state.agentNativeRequestHistory
import dev.ipf.whitenoise.android.state.agentSettlementIds
import dev.ipf.whitenoise.android.state.ownAgentRequests
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native history carries durable requests and confirmations superseded by later item edits. */
@Composable
internal fun ObserveAgentSettlements(
    controller: ConversationController,
    progress: AgentRequestProgress,
    rows: List<TimelineMessageRecordFfi>,
) {
    val account = controller.conversationAccountRef ?: return
    val group = controller.group.groupIdHex
    val targets = remember(rows) { rows.mapNotNull { it.requestTarget() } }
    val replay = progress.requestReplay()
    val ids = replay.admittedIds
    val revision = progress.historyRevision
    if (ids.isNotEmpty()) SideEffect { progress.reconcile(rows.asSequence()) }
    LaunchedEffect(controller, progress, targets, controller.groupRecoveryStatus, replay, revision) {
        if (targets.isEmpty() && ids.isEmpty()) return@LaunchedEffect
        // Collect serially so a burst of reconnects cannot keep cancelling a slow recovery read.
        snapshotFlow { progress.recoveryRevision }.collect {
            if (progress.historyRevision != revision || progress.requestReplay() != replay) return@collect
            val native =
                runCatchingCancellable {
                    controller.appState.marmotIo {
                        agentNativeRequestHistory(account, group, targets, replay)
                    }
                }.getOrNull() ?: return@collect
            if (progress.reconcileHistory(native, targets, revision)) controller.presentAgentDeliveryFailure()
        }
    }
}

/** A later edit can replace a settlement in the timeline before Compose observes it. */
@Composable
internal fun ObserveAgentSettlementEvents(
    controller: ConversationController,
    progress: AgentRequestProgress,
) {
    val account = controller.conversationAccountRef ?: return
    val group = controller.group.groupIdHex
    // A person may leave before the native admission callback starts the subscription.
    DisposableEffect(controller, progress, account, group) {
        onDispose { progress.recoverMissedModelReceipts() }
    }
    val admitted = progress.hasAdmittedRequests
    LaunchedEffect(controller, progress, account, group, admitted) {
        if (!admitted) return@LaunchedEffect
        launch { observeAgentDeliveryFailures(controller, progress, account, group) }
        // A receipt can arrive after the recovery read. Reconnect only while a model is waiting.
        var retry = STREAM_RETRY_MS
        while (true) {
            progress.watchSettlementStream { readSettlementStream(controller, progress, account, group) }
            delay(retry)
            // An unrelated request can keep this effect mounted until a later model selection.
            snapshotFlow { progress.hasPendingModelReceipt }.first { it }
            retry = (retry * 2).coerceAtMost(MAX_STREAM_RETRY_MS)
        }
    }
}

/** Cover replies that arrived between the history read and registration of the native subscription. */
private suspend fun readSettlementStream(
    controller: ConversationController,
    progress: AgentRequestProgress,
    account: String,
    group: String,
) {
    val opening = progress.requestReplay().models.keys
    val kinds = if (opening.isEmpty()) AGENT_SETTLEMENT_KINDS else AGENT_SETTLEMENT_KINDS + AgentItemReader.REQUEST_KIND
    val limit = if (opening.isNotEmpty()) AGENT_RECENT_SETTLEMENTS else 1u
    val stream =
        withContext(NonCancellable) {
            controller.appState.marmotIo {
                subscribeMessages(account, group, limit, kinds)
            }
        }
    stream.use {
        // Read on IO and update progress on the caller’s dispatcher.
        val snapshot = withContext(Dispatchers.IO) { stream.snapshot() }
        progress.applySettlementSnapshot(snapshot, opening)
        progress.observeLiveSettlements {
            while (true) {
                val update = withContext(Dispatchers.IO) { stream.next() }
                val event = (update as? MessageUpdateFfi.Message)?.received?.message ?: break
                if (event.kind in AGENT_SETTLEMENT_KINDS) {
                    progress.observeModelSettlements(event.agentModelSettlements())
                    progress.confirm(event.sender, event.tags.agentSettlementIds())
                }
            }
        }
    }
}

/** Request rows mark how far the snapshot reaches. Only agent responses can settle a request. */
private fun AgentRequestProgress.applySettlementSnapshot(
    snapshot: List<AppMessageRecordFfi>,
    opening: Set<String>,
) {
    snapshot.filter { !it.invalidated && it.kind in AGENT_SETTLEMENT_KINDS }.forEach {
        observeModelSettlements(it.agentModelSettlements())
        confirm(it.sender, it.tags.agentSettlementIds())
    }
    // A full page without the admitted request may have pushed its receipt out too.
    if (opening.isNotEmpty() && snapshot.size.toUInt() == AGENT_RECENT_SETTLEMENTS) {
        recoverMissingRequests(opening - snapshot.map { it.messageIdHex }.toSet())
    }
}

/** Raw subscriptions carry received events only. A local rejection leaves an invalidated request. */
private suspend fun observeAgentDeliveryFailures(
    controller: ConversationController,
    progress: AgentRequestProgress,
    account: String,
    group: String,
) {
    while (progress.hasAdmittedRequests) {
        delay(AGENT_DELIVERY_CHECK_MILLIS)
        val ids = progress.admittedEventIds
        val failed =
            runCatchingCancellable {
                controller.appState.marmotIo {
                    ownAgentRequests(account, group)
                        .filter { it.invalidated && it.messageIdHex in ids }
                        .map { it.messageIdHex }
                        .toSet()
                }
            }.getOrNull().orEmpty()
        if (progress.reject(failed)) controller.presentAgentDeliveryFailure()
    }
}

/**
 * Returns the row as a request target while it is a running or waiting turn, approval, question or session with an id,
 * or null for rows the viewer cannot act on.
 */
private fun TimelineMessageRecordFfi.requestTarget(): AgentRequestTarget? {
    val item = agentItem?.takeUnless { deleted || invalidationStatus != null } ?: return null
    val canAct =
        when (item.itemType) {
            "session" -> item.state in OPEN_STATES && !item.session.isNullOrBlank()
            "turn", "approval", "question" -> item.state in OPEN_STATES
            else -> false
        }
    return AgentRequestTarget(messageIdHex, sender, isSession = item.itemType == "session").takeIf { canAct }
}

/** Shows a transient notice that an agent request was not delivered. */
private fun ConversationController.presentAgentDeliveryFailure() {
    presentConversationTransient(R.string.agent_request_failed, TransientNoticeKind.Information)
}

private val OPEN_STATES = setOf(AgentItemStateFfi.RUNNING, AgentItemStateFfi.WAITING)
private const val STREAM_RETRY_MS = 1_000L
private const val MAX_STREAM_RETRY_MS = 8_000L
private const val AGENT_DELIVERY_CHECK_MILLIS = 15_000L
