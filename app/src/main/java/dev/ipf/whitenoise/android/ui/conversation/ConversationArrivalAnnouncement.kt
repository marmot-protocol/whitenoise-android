package dev.ipf.whitenoise.android.ui.conversation

import android.content.res.Resources
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.UniqueTimelineList
import dev.ipf.whitenoise.android.state.isChatOrThreadMessage

/**
 * Chat and thread messages someone else sent among the rows a live append added after [previousLatestId], oldest
 * first. An unknown [previousLatestId] means the timeline was replaced rather than appended to, so nothing counts as
 * arrived. Rows in [previousRowIds] were already rendered, so one that a reorder moved past the anchor is not new.
 */
internal fun conversationIncomingArrivals(
    renderedTimeline: List<TimelineMessage>,
    previousLatestId: String,
    previousRowIds: Set<String>,
    isMine: (TimelineMessage) -> Boolean,
): List<TimelineMessage> {
    val previousIndex = indexOfPresentationIdFromTail(renderedTimeline, previousLatestId)
    if (previousIndex < 0 || previousIndex >= renderedTimeline.lastIndex) return emptyList()
    val arrivals = ArrayList<TimelineMessage>(renderedTimeline.lastIndex - previousIndex)
    for (index in (previousIndex + 1) until renderedTimeline.size) {
        val row = renderedTimeline[index]
        if (row.isChatOrThreadMessage() && row.presentationId !in previousRowIds && !isMine(row)) {
            arrivals.add(row)
        }
    }
    return arrivals
}

/** Finds [presentationId] scanning from the live tail so steady-state appends resolve in O(delta). */
internal fun indexOfPresentationIdFromTail(
    timeline: List<TimelineMessage>,
    presentationId: String?,
): Int {
    var found = -1
    if (presentationId != null) {
        for (index in timeline.lastIndex downTo 0) {
            if (timeline[index].presentationId == presentationId) {
                found = index
                break
            }
        }
    }
    return found
}

/** True when [presentationId] is present in [timeline], scanning from the live tail in O(delta). */
internal fun timelineContainsPresentationIdFromTail(
    timeline: List<TimelineMessage>,
    presentationId: String?,
): Boolean = indexOfPresentationIdFromTail(timeline, presentationId) >= 0

/** Finds [messageId] scanning from the live tail so incoming-append landing probes resolve in O(delta). */
internal fun indexOfMessageIdFromTail(
    timeline: List<TimelineMessage>,
    messageId: String,
): Int {
    var found = -1
    for (index in timeline.lastIndex downTo 0) {
        if (timeline[index].record.messageIdHex == messageId) {
            found = index
            break
        }
    }
    return found
}

/**
 * Which rows the open chat has already rendered, so a row that a display-position reorder moves past the followed
 * anchor is never announced as an arrival. Rows the follow pass saw and rows an older page added above the anchor
 * both count.
 */
internal class ConversationArrivalBaseline {
    private val renderedIds = HashSet<String>()
    private var lastLineageId: Long = 0L
    private var lastObservedSize: Int = 0

    private fun isSameLineageAppend(timeline: List<TimelineMessage>): Boolean {
        val unique = timeline as? UniqueTimelineList ?: return false
        return unique.lineageId != 0L && unique.lineageId == lastLineageId && unique.size >= lastObservedSize
    }

    /** After any timeline change, rows up to the followed [anchorId] are known, including an older page above it. */
    fun noteRendered(
        timeline: List<TimelineMessage>,
        anchorId: String?,
    ) {
        if (anchorId == null || timeline.isEmpty()) return
        val end = indexOfPresentationIdFromTail(timeline, anchorId)
        val startIndex = if (isSameLineageAppend(timeline)) lastObservedSize else 0
        for (index in startIndex..end) renderedIds += timeline[index].presentationId
    }

    // Rows a newer page adds while the window is detached from the live tail are history, not arrivals.
    private var followedAtLiveTail = false

    /**
     * A follow pass that cannot be an append: every row it shows is known. [reachesLiveTail] says whether the window
     * now ends at the newest message.
     */
    fun markAllRendered(
        timeline: List<TimelineMessage>,
        reachesLiveTail: Boolean,
    ) {
        val lineage = (timeline as? UniqueTimelineList)?.lineageId ?: 0L
        val sameLineageAppend =
            lineage != 0L &&
                lineage == lastLineageId &&
                timeline.size >= lastObservedSize
        val startIndex = if (sameLineageAppend) lastObservedSize else 0
        for (index in startIndex until timeline.size) {
            renderedIds += timeline[index].presentationId
        }
        lastLineageId = lineage
        lastObservedSize = timeline.size
        followedAtLiveTail = reachesLiveTail
    }

    /**
     * A follow pass: the arrivals after [previousLatestId], or none when the pass is not an append or the previous
     * window did not reach the live tail. Every row it shows is known afterwards.
     */
    fun follow(
        timeline: List<TimelineMessage>,
        previousLatestId: String?,
        reachesLiveTail: Boolean,
        isMine: (TimelineMessage) -> Boolean,
    ): List<TimelineMessage> {
        val arrivals =
            previousLatestId
                ?.takeIf { followedAtLiveTail }
                ?.let { conversationIncomingArrivals(timeline, it, renderedIds, isMine) }
                .orEmpty()
        markAllRendered(timeline, reachesLiveTail)
        return arrivals
    }
}

/**
 * What the screen reader hears when messages arrive in the open chat, or null when nothing arrived. One message names
 * its sender; a burst is counted, so a busy group does not queue one announcement per message.
 */
internal fun conversationArrivalAnnouncement(
    arrivals: List<TimelineMessage>,
    senderName: (TimelineMessage) -> String,
    resources: Resources,
): String? =
    when (arrivals.size) {
        0 -> null
        1 -> resources.getString(R.string.conversation_new_message_from, senderName(arrivals.single()))
        else -> resources.getQuantityString(R.plurals.conversation_new_messages, arrivals.size, arrivals.size)
    }
