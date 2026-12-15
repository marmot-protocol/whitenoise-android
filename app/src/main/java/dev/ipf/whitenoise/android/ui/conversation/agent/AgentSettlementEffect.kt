@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.MessageUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.isOpenSubagentTask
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
    val targets = remember(rows, threadTask) { agentRequestTargets(rows, threadTask) }
    val ids = progress.admittedEventIds
    val revision = progress.historyRevision
    if (ids.isNotEmpty()) SideEffect { progress.reconcile(rows.asSequence()) }
    LaunchedEffect(controller, targets, controller.groupRecoveryStatus, ids, revision) {
        if (targets.isEmpty() && ids.isEmpty()) return@LaunchedEffect
        val native =
            runCatchingCancellable {
                controller.appState.marmotIo { agentNativeRequestHistory(account, group, targets, ids) }
            }.getOrNull() ?: return@LaunchedEffect
        if (progress.reconcileHistory(native, targets, revision)) controller.presentAgentDeliveryFailure()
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
    LaunchedEffect(controller, account, group, admitted) {
        if (!admitted) return@LaunchedEffect
        runCatchingCancellable {
            val stream =
                withContext(NonCancellable) {
                    controller.appState.marmotIo { subscribeMessages(account, group, 1u, AGENT_SETTLEMENT_KINDS) }
                }
            stream.use {
                // The blocking native reads run on IO; confirmations write progress state back on this dispatcher.
                withContext(Dispatchers.IO) { stream.snapshot() }.filterNot { it.invalidated }.forEach {
                    progress.observeModelSettlements(it.agentModelSettlements())
                    progress.confirm(it.sender, it.tags.agentSettlementIds())
                }
                while (true) {
                    val update = withContext(Dispatchers.IO) { stream.next() }
                    val event = (update as? MessageUpdateFfi.Message)?.received?.message ?: break
                    progress.observeModelSettlements(event.agentModelSettlements())
                    progress.confirm(event.sender, event.tags.agentSettlementIds())
                }
            }
        }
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

/** History targets for the activity page and any open thread parent outside that page. */
internal fun agentRequestTargets(
    rows: List<TimelineMessageRecordFfi>,
    threadTask: AgentItem? = null,
): List<AgentRequestTarget> =
    buildList {
        rows.mapNotNullTo(this) { it.requestTarget() }
        val parent = threadTask?.takeIf { it.isOpenSubagentTask() }
        if (parent != null && rows.none { it.messageIdHex == parent.rowId }) {
            add(AgentRequestTarget(parent.rowId, parent.agentPubkeyHex))
        }
    }

/** Only open rows offering controls can restore a pending request. */
private fun TimelineMessageRecordFfi.requestTarget(): AgentRequestTarget? {
    val item =
        agentItem?.takeUnless { deleted || invalidationStatus != null || it.state !in OPEN_STATES } ?: return null
    val canAct =
        when (item.itemType) {
            "session" -> !item.session.isNullOrBlank()
            "turn", "approval", "question" -> true
            "task" -> asSubagentTask() != null
            else -> false
        }
    return AgentRequestTarget(messageIdHex, sender, isSession = item.itemType == "session").takeIf { canAct }
}

/** Shows a transient notice that an agent request was not delivered. */
private fun ConversationController.presentAgentDeliveryFailure() {
    presentConversationTransient(R.string.agent_request_failed, TransientNoticeKind.Information)
}

private val OPEN_STATES = setOf(AgentItemStateFfi.RUNNING, AgentItemStateFfi.WAITING)
private const val AGENT_DELIVERY_CHECK_MILLIS = 15_000L
