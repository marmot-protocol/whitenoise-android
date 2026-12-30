package dev.ipf.whitenoise.android.state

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

/** Drops the rows that a page proves gone. */
internal fun ConversationController.removeDepartedRows(ids: Set<String>) {
    noteMessagesGone(ids)
    ids.forEach(::removeProjectedRecord)
}
