@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.agentNativeRequestHistory
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * Restores a Stop sent before a restart for each open turn of [turns] that is not among the loaded messages, whose own
 * recovery is [ObserveAgentSettlements]. Turns that [observed] holds have an observer already.
 */
@Composable
internal fun ObserveAgentTurnSettlements(
    controller: ConversationController,
    progress: AgentRequestProgress,
    turns: List<AgentItem>,
    observed: List<AgentItem> = emptyList(),
) {
    val targets by remember(controller, turns, observed) {
        derivedStateOf {
            val known = controller.agentTimeline.rows.map { it.source.messageId } + observed.map { it.rowId }
            turns
                .filter { it.state.isOpen && it.rowId !in known }
                .map { AgentRequestTarget(it.rowId, it.agentPubkeyHex) }
                .distinct()
        }
    }
    if (targets.isNotEmpty()) RecoverAgentRequests(controller, progress, targets)
}

/** Reads this device's sent requests for [targets] again whenever they, the group or the requests on wait change. */
@Composable
internal fun RecoverAgentRequests(
    controller: ConversationController,
    progress: AgentRequestProgress,
    targets: List<AgentRequestTarget>,
) {
    val account = controller.conversationAccountRef ?: return
    val group = controller.group.groupIdHex
    val replay = progress.requestReplay()
    val revision = progress.historyRevision
    LaunchedEffect(controller, progress, targets, controller.groupRecoveryStatus, replay, revision) {
        if (targets.isEmpty() && replay.admittedIds.isEmpty()) return@LaunchedEffect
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
