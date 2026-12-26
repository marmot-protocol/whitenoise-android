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

    /** Whether there is history before the oldest row held, which can be older than the window's first row. */
    var hasMoreBefore by mutableStateOf(false)
        private set
    var hasMoreAfter by mutableStateOf(false)

    /**
     * Publishes a page and reports whether the newest boundary moved or gained more history. A page behind held rows
     * ([keepsRowsBefore]) only says that something is before itself, which those rows are, so the last answer about
     * what lies before them stays.
     */
    fun publish(
        page: TimelinePageFfi,
        precomputedMessageIds: List<String>? = null,
        keepsRowsBefore: Boolean = false,
    ): Boolean {
        val nextIds = precomputedMessageIds ?: page.messages.map(TimelineMessageRecordFfi::messageIdHex)
        val newerEdgeChanged = nextIds.lastOrNull() != messageIds.lastOrNull() || (page.hasMoreAfter && !hasMoreAfter)
        messageIds = nextIds
        if (!keepsRowsBefore) hasMoreBefore = page.hasMoreBefore
        hasMoreAfter = page.hasMoreAfter
        return newerEdgeChanged
    }

    /** Notes that the oldest rows held were dropped to save memory and can be paged in again. */
    fun onOldestRowsEvicted() {
        hasMoreBefore = true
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
    val newerEdgeChanged =
        updatePagination && window.pagePosition.publish(page, prepared.rawMessageIds, prepared.keepsRowsBefore)
    automaticPaging.onPageApplied(replaceWindow, revision, renewNewerDemand = newWindow || newerEdgeChanged)
}
