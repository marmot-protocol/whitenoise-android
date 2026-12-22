@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.isOpenSubagentTask
import dev.ipf.whitenoise.android.core.agent.isSubagentTask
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
import kotlinx.coroutines.withContext

/** Native history carries durable requests and confirmations superseded by later item edits. */
@Composable
internal fun ObserveAgentSettlements(
    controller: ConversationController,
    progress: AgentRequestProgress,
    rows: List<TimelineMessageRecordFfi>,
    threadTask: AgentItem? = null,
) {
    val account = controller.conversationAccountRef ?: return
    val group = controller.group.groupIdHex
    ClearClosedQuestionDrafts(controller, account, rows)
    val taskInputs =
        remember(rows) {
            rows.mapNotNull { row ->
                if (row.agentItem?.state in OPEN_AGENT_STATES) row.subagentTaskInput() else null
            }
        }
    val subagentIds =
        remember(controller, taskInputs) {
            taskInputs
                .filter { controller.agentTimeline.itemFor(it)?.isSubagentTask() == true }
                .mapTo(HashSet()) { it.rowId }
        }
    val targets =
        remember(rows, threadTask, subagentIds) {
            agentRequestTargets(rows, threadTask) { it.messageIdHex in subagentIds }
        }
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
        onDispose(progress.mountSettlementObserver())
    }
    // Delays pause in deep sleep. Recalculate even a partially elapsed wait whenever the chat resumes.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val deadline = progress.nextDeadline
    LaunchedEffect(progress, deadline, lifecycle) {
        if (deadline == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { progress.awaitRequestTimeout(deadline) }
    }
    val waiting = progress.hasPendingDeliveries
    LaunchedEffect(controller, progress, waiting) {
        if (waiting) observeAgentDeliveryFailures(controller, progress, account, group)
    }
    val admitted = progress.hasAdmittedRequests
    LaunchedEffect(controller, progress, account, group, admitted) {
        if (!admitted) return@LaunchedEffect
        // A receipt can arrive after the recovery read, even when only a Stop is outstanding.
        var retry = STREAM_RETRY_MS
        while (progress.hasAdmittedRequests) {
            progress.watchSettlementStream { readSettlementStream(controller, progress, account, group) }
            delay(retry)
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
    val opening = progress.admittedEventIds
    if (opening.isEmpty()) return
    val kinds = AGENT_SETTLEMENT_KINDS + AgentItemReader.REQUEST_KIND

    @Suppress("MissingUseCall") // The following stream.use owns the subscription.
    val stream =
        withContext(NonCancellable) {
            controller.appState.marmotIo {
                subscribeMessages(account, group, AGENT_RECENT_SETTLEMENTS, kinds)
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
    // A full page can hide an older receipt for a request that was already pending at registration.
    if (opening.isNotEmpty() && snapshot.size.toUInt() == AGENT_RECENT_SETTLEMENTS) {
        recoverUnsettledSnapshotRequests(opening, snapshot.mapTo(mutableSetOf()) { it.messageIdHex })
    }
}

/** Resume the original wait if the conversation was closed and reopened before the deadline. */
internal suspend fun AgentRequestProgress.awaitRequestTimeout(deadline: Long) {
    // Handler uses uptime. Its millisecond boundary can precede the elapsed-realtime deadline.
    var remaining = waitMillis(deadline)
    while (remaining > 0L) {
        delay(remaining)
        remaining = waitMillis(deadline)
    }
    expireRequests()
}

/** Raw subscriptions carry received events only. A local rejection leaves an invalidated request. */
private suspend fun observeAgentDeliveryFailures(
    controller: ConversationController,
    progress: AgentRequestProgress,
    account: String,
    group: String,
) {
    while (progress.hasPendingDeliveries) {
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

/** Keeps agent controls and both item and ordinary-message settlement receipts in the observation. */
internal fun TimelineMessageRecordFfi.isAgentSettlementRow() = agentItem != null || tags.agentSettlementIds().any()

/** History targets for the activity page and any open thread parent outside that page. */
internal fun agentRequestTargets(
    rows: List<TimelineMessageRecordFfi>,
    threadTask: AgentItem? = null,
    isSubagent: (TimelineMessageRecordFfi) -> Boolean = ::isSubagentTaskRow,
): List<AgentRequestTarget> =
    buildList {
        rows.mapNotNullTo(this) { requestTarget(it, isSubagent) }
        val parent = threadTask?.takeIf { it.isOpenSubagentTask() }
        if (parent != null && rows.none { it.messageIdHex == parent.rowId }) {
            add(AgentRequestTarget(parent.rowId, parent.agentPubkeyHex))
        }
    }

/** Classifies a task that was read outside a conversation's shared presentation. */
private fun isSubagentTaskRow(row: TimelineMessageRecordFfi): Boolean {
    val input = row.subagentTaskInput() ?: return false
    return AgentItemReader.read(input)?.isSubagentTask() == true
}

/** Only open rows offering controls can restore a pending request. */
private fun requestTarget(
    row: TimelineMessageRecordFfi,
    isSubagent: (TimelineMessageRecordFfi) -> Boolean,
): AgentRequestTarget? {
    val unavailable = row.deleted || row.invalidationStatus != null
    val item = row.agentItem?.takeUnless { unavailable || it.state !in OPEN_AGENT_STATES } ?: return null
    val canAct =
        when (item.itemType) {
            "session" -> !item.session.isNullOrBlank()
            "turn", "approval", "question" -> true
            "task" -> isSubagent(row)
            else -> false
        }
    return AgentRequestTarget(row.messageIdHex, row.sender, isSession = item.itemType == "session").takeIf { canAct }
}

/** Shows a transient notice that an agent request was not delivered. */
private fun ConversationController.presentAgentDeliveryFailure() {
    presentConversationTransient(R.string.agent_request_failed, TransientNoticeKind.Information)
}

internal val OPEN_AGENT_STATES = setOf(AgentItemStateFfi.RUNNING, AgentItemStateFfi.WAITING)
private const val STREAM_RETRY_MS = 1_000L
private const val MAX_STREAM_RETRY_MS = 8_000L
private const val AGENT_DELIVERY_CHECK_MILLIS = 15_000L
