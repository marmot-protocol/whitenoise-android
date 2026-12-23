package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi

/** Observable raw window position, including IDs for rows hidden from the transcript. */
internal class ConversationPagePosition {
    var messageIds by mutableStateOf(emptyList<String>())
        private set
    var hasMoreBefore by mutableStateOf(false)
        private set
    var hasMoreAfter by mutableStateOf(false)

    /** Publishes a page and reports whether the newest boundary moved or gained more history. */
    fun publish(
        page: TimelinePageFfi,
        precomputedMessageIds: List<String>? = null,
    ): Boolean {
        val nextIds = precomputedMessageIds ?: page.messages.map(TimelineMessageRecordFfi::messageIdHex)
        val newerEdgeChanged = nextIds.lastOrNull() != messageIds.lastOrNull() || (page.hasMoreAfter && !hasMoreAfter)
        messageIds = nextIds
        hasMoreBefore = page.hasMoreBefore
        hasMoreAfter = page.hasMoreAfter
        return newerEdgeChanged
    }

    /** Drops the retired window's IDs while retaining the last known pagination flags. */
    fun clearMessageIds() {
        messageIds = emptyList()
    }
}

/** Records the committed position and renews forward demand only for a changed edge or generation. */
@Suppress("LongParameterList")
internal fun ConversationController.commitPagePosition(
    page: TimelinePageFfi,
    prepared: PreparedWindowApply,
    updatePagination: Boolean,
    replaceWindow: Boolean,
    previousFrame: ConversationWindowFrame?,
    nextFrame: ConversationWindowFrame?,
) {
    val revision = nextFrame?.revision
    val newWindow = revision != null && revision.generation != previousFrame?.revision?.generation
    val newerEdgeChanged = updatePagination && window.pagePosition.publish(page, prepared.rawMessageIds)
    automaticPaging.onPageApplied(replaceWindow, revision, renewNewerDemand = newWindow || newerEdgeChanged)
}
