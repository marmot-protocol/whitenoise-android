package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi

/** True for an optimistic tombstone or a retained timeline row whose projection is deleted. */
internal fun ConversationController.isMessageDeleted(messageId: String): Boolean =
    messageId in deletedMessageIds || retainedTimelineItem(messageId)?.projected?.deleted == true

/** Whether [id] is deleted, or was removed from the chat after this controller loaded it. */
internal fun ConversationController.isMessageKnownGone(id: String) = id in window.goneMessageIds || isMessageDeleted(id)

/** Tells the screen that [ids] left the chat for good, and remembers it after the screen has processed the notice. */
internal fun ConversationController.noteMessagesGone(ids: Collection<String>) {
    if (ids.isEmpty()) return
    pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds + ids
    window.goneMessageIds += ids
}

/** A page or an update that holds [messageId] again proves that it is back, for the screen and for later checks. */
internal fun ConversationController.retirePendingTimelineRemoval(messageId: String) {
    window.goneMessageIds -= messageId
    if (messageId in pendingTimelineRemovedMessageIds) {
        pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds - messageId
    }
}

/** Drops the rows [ids] that [page] proves gone. An open reply or edit can be gone with a row dropped earlier. */
internal fun ConversationController.removeDepartedRows(
    ids: Set<String>,
    page: TimelinePageFfi? = null,
) {
    noteMessagesGone(ids + openTargetsMissingFrom(page))
    ids.forEach(::removeProjectedRecord)
}

/** The open reply and edit that a [page] with the whole history lacks, unless a send of this device still owns them. */
private fun ConversationController.openTargetsMissingFrom(page: TimelinePageFfi?): Set<String> {
    val wholeHistory = page?.takeUnless { it.hasMoreBefore || it.hasMoreAfter } ?: return emptySet()
    val open = listOfNotNull(replyingTo?.messageIdHex, editingMessageId).map(::confirmedReplyTarget)
    val missing = open.filterTo(HashSet()) { isPublishableReplyTarget(it) && it !in window.goneMessageIds }
    if (missing.isNotEmpty()) {
        missing -= wholeHistory.messages.mapTo(HashSet()) { it.messageIdHex }
        missing -= pendingProjectionsAwaitingBridge.keys
        missing -= optimisticMessages.values.mapTo(HashSet()) { it.record.messageIdHex }
        // An accepted text keeps its send token on its row until its own row arrives.
        missing -= acceptedPendingTextOptimisticIds.filterValues { "msg:$it" in optimisticMessages }.keys
    }
    return missing
}
