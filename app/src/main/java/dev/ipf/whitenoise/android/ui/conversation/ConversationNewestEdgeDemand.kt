package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isLoadingPage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/** An eligible forward page waits for idle and for the layout of its current publication and trailing rows. */
internal fun ConversationController.awaitingNewerPagingLayout(
    anchored: Boolean,
    viewport: ConversationTimelineViewport,
    trailingRowCount: Int,
): Boolean {
    val eligible = anchored && hasMoreAfterTimeline && !automaticNewerPagingBlocked
    val waitingForWindow = window.readySubscription == null || isLoadingPage
    return eligible && (waitingForWindow || !viewport.hasMeasuredTimeline(timeline, trailingRowCount))
}

/** Ignore pending layout or window readiness without reoffering the same completed request. */
internal suspend fun collectNewestEdgeRequests(
    readDemand: () -> NewestEdgeRequest?,
    handleDemand: suspend (NewestEdgeRequest) -> Unit,
) {
    snapshotFlow(readDemand)
        .filterNotNull()
        .distinctUntilChanged()
        .collect { handleDemand(it) }
}
