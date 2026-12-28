package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.translation.retireRemovals

/**
 * Retires removed rows from [translator], then keeps [selectedMessages] current for as long as the screen shows
 * [activeSelectionTimeline]; null means that nothing is selected. Both steps use one set of removals. The periodic
 * recheck of photos that only MDK holds waits while the screen is stopped.
 */
@Suppress("LongParameterList")
@Composable
internal fun ConversationSelectionEffect(
    controller: ConversationController,
    translator: ConversationTranslationSession,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    activeSelectionTimeline: ConversationTimelineSelectionIndex?,
    eligibilityNowSeconds: ULong,
    mediaCacheRevisionState: State<Long>,
    batchActionStates: ConversationBatchActionStates,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(
        controller,
        selectedMessages,
        activeSelectionTimeline,
        eligibilityNowSeconds,
        controller.deletedMessageIds,
        controller.pendingTimelineRemovedMessageIds,
        lifecycle,
    ) {
        val pendingTimelineRemovals = controller.pendingTimelineRemovedMessageIds
        if (pendingTimelineRemovals.isNotEmpty()) {
            translator.retireRemovals(pendingTimelineRemovals, controller::acknowledgeTimelineRemovals)
        }
        observeBatchSelectionCache(
            controller = controller,
            selectedMessages = selectedMessages,
            timeline = activeSelectionTimeline,
            pendingTimelineRemovedMessageIds = pendingTimelineRemovals,
            eligibilityNowSeconds = eligibilityNowSeconds,
            mediaCacheRevisionState = mediaCacheRevisionState,
            actionStates = batchActionStates,
            lifecycle = lifecycle,
        )
    }
}
