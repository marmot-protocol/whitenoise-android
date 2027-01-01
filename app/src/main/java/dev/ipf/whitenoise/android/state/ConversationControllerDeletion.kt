package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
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
    endRemovedComposerTargets(ids)
}

/** A deleted first echo can retire either the temporary token or the already rekeyed sent row. */
internal fun ConversationController.finishDeletedEcho(
    record: TimelineMessageRecordFfi,
    retiredId: String,
) {
    if (retiredId != record.messageIdHex && isPublishableReplyTarget(record.messageIdHex)) {
        if (replyingTo?.messageIdHex == retiredId || editingMessageId == retiredId) {
            window.sentReplyIds[retiredId] = record.messageIdHex
        }
    }
    if (record.deleted) endRemovedComposerTargets(setOfNotNull(record.messageIdHex, record.clientToken, retiredId))
}

/** Only the affected composer mode ends. A send still waiting for its authoritative row keeps ownership. */
private fun ConversationController.endRemovedComposerTargets(ids: Collection<String>) {
    val reply = replyingTo?.messageIdHex
    if (reply != null && targetRemoved(reply, ids)) replyingTo = null
    // A returning row clears the timeline marker, but cannot revive a quote hidden by a pending send.
    val pending = unsavedEdits.pendingReply?.targetMessageIdHex
    if (pending != null && targetRemoved(pending, ids)) unsavedEdits.pendingReply = null
    val edit = editingMessageId ?: return
    if (targetRemoved(edit, ids)) {
        editSessionRevision++
        pendingMessageEditHandoff.abandon(pendingEditKey(edit))
        val draftEmpty = appState.draftFor(boundAccountRef, group.groupIdHex).isNullOrEmpty()
        val revision = unsavedEdits.detachedRevision(edit, draftEmpty)
        unsavedEdits.openMessageEditor(edit)?.finishEdit(keepRevision = revision != null)
        if (revision != null) appState.setDraft(boundAccountRef, group.groupIdHex, revision)
        unsavedEdits.closeRemovedEdit(copiedToDraft = revision != null)
    }
}

/** A selection made while sending may still name the local token even after its row has left the window. */
private fun ConversationController.targetRemoved(
    selected: String,
    ids: Collection<String>,
): Boolean {
    val target = composerTargetId(selected)
    return (target in ids || selected in ids) &&
        !localSendOwns(target) &&
        (target == selected || !localSendOwns(selected))
}

/** Follow the same token-to-event mapping used for replies, including a confirmed pending edit. */
private fun ConversationController.composerTargetId(selected: String): String =
    pendingMessageEditHandoff.confirmedTarget(pendingEditKey(selected))
        ?: window.sentReplyIds[selected]?.takeIf(::isPublishableReplyTarget)
        ?: confirmedReplyTarget(selected)

/** An accepted text keeps its token on the optimistic row until its authoritative row arrives. */
private fun ConversationController.localSendOwns(id: String): Boolean =
    id in pendingProjectionsAwaitingBridge ||
        optimisticMessages.values.any { it.record.messageIdHex == id } ||
        acceptedPendingTextOptimisticIds[id]?.let { "msg:$it" in optimisticMessages } == true

/** Returning rows retire the removal notice. A deleted row is still a tombstone, not a restored target. */
internal fun ConversationController.reconcileTimelineRemoval(record: TimelineMessageRecordFfi) {
    val messageId = record.messageIdHex
    val token = record.clientToken
    val selected = replyingTo?.messageIdHex == token || editingMessageId == token
    if (token != null && selected && isPublishableReplyTarget(messageId)) {
        window.sentReplyIds[token] = messageId
    }
    if (record.deleted) {
        window.goneMessageIds += messageId
        endRemovedComposerTargets(setOf(messageId))
    } else {
        window.goneMessageIds -= messageId
    }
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
    val hidden = unsavedEdits.pendingReply?.targetMessageIdHex
    val open = listOfNotNull(replyingTo?.messageIdHex, editingMessageId, hidden).map(::composerTargetId)
    val missing = open.filterTo(HashSet(), ::isPublishableReplyTarget)
    if (missing.isNotEmpty()) {
        missing -= wholeHistory.messages.mapTo(HashSet()) { it.messageIdHex }
        missing.removeAll { localSendOwns(it) }
    }
    return missing
}
