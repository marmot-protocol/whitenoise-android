package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.MessageRevisionEditor

/** The mounted composer that shows the edit of [messageId], if there is one. */
private fun ConversationDictationController.openEditor(
    accountRef: String,
    groupIdHex: String,
    messageId: String,
): MessageRevisionEditor? = mountedEdits(accountRef, groupIdHex)?.openMessageEditor(messageId)

/** The open edit of [editingMessageId], or the unsent draft without one. Null means that edit cannot be reached. */
internal fun ConversationDictationController.readOriginDraft(
    accountRef: String,
    groupIdHex: String,
    editingMessageId: String?,
): ConversationDictationDraftSnapshot? =
    if (editingMessageId == null) {
        readDraft(accountRef, groupIdHex)
    } else {
        openEditor(accountRef, groupIdHex, editingMessageId)?.let {
            ConversationDictationDraftSnapshot(it.currentValue, it.contentGeneration)
        }
    }

/** The text the transcript will be inserted into: the open edit of [target], or the unsent draft. */
internal fun ConversationDictationController.readTargetDraft(target: ConversationDictationTarget) =
    readOriginDraft(target.accountRef, target.groupIdHex, target.editingMessageId)

/** Writes the target's draft or open edit unless that changed since [expectedRevision] or edits a deleted message. */
internal fun ConversationDictationController.writeTargetDraft(
    target: ConversationDictationTarget,
    expectedRevision: Long,
    value: TextFieldValue,
): Long? {
    val messageId =
        target.editingMessageId
            ?: return writeDraft(target.accountRef, target.groupIdHex, expectedRevision, value)
    val editor =
        openEditor(target.accountRef, target.groupIdHex, messageId)
            ?.takeIf { it.contentGeneration == expectedRevision && !editedMessageDeleted(target) }
    editor?.updateValue(value)
    return editor?.contentGeneration
}

/** The completing write of a draft may be deferred by the host; an open edit lives in memory and never is. */
internal fun ConversationDictationController.completeTargetDraft(
    target: ConversationDictationTarget,
    expectedRevision: Long,
    value: TextFieldValue,
): ConversationDictationDraftWrite {
    val hostWrite = completionWrite?.takeIf { target.editingMessageId == null }
    return if (hostWrite == null) {
        writeTargetDraft(target, expectedRevision, value)?.let(ConversationDictationDraftWrite::Written)
            ?: ConversationDictationDraftWrite.Refused
    } else {
        hostWrite(target.accountRef, target.groupIdHex, expectedRevision, value)
    }
}

/** Tells the origin composer to load the stored draft again; an open edit already shows its text. */
internal fun ConversationDictationController.publishDraftRevision(target: ConversationDictationTarget) {
    if (target.editingMessageId != null) return
    publishDraftRevision(target.accountRef, target.groupIdHex)
}

/**
 * Tells an open composer of this chat to load the stored draft again, and fences the writes of the editor it
 * replaces, after something other than its own typing rewrote the draft.
 */
internal fun ConversationDictationController.publishDraftRevision(
    accountRef: String,
    groupIdHex: String,
) {
    val key = ConversationDictationKey.from(accountRef, groupIdHex)
    completionRevisions[key] = (completionRevisions[key] ?: 0) + 1
}

/** Send publishes a message, which an edit never does; Cancel, Paste and Send belong to a waiting recording first. */
internal val ConversationDictationController.sendOffered: Boolean
    get() = (controlledFollowUp?.target ?: state.target)?.editingMessageId == null

/** Whether the target's edit is still open, or null while its conversation is unmounted. */
internal fun ConversationDictationController.messageEditOpen(target: ConversationDictationTarget): Boolean? =
    mountedEdits(target.accountRef, target.groupIdHex)?.let { it.messageId == target.editingMessageId }

/** Whether [target] edits a message that its open chat knows was deleted, although the editor can still show it. */
internal fun ConversationDictationController.editedMessageDeleted(target: ConversationDictationTarget): Boolean {
    val messageId = target.editingMessageId ?: return false
    return mountedEdits(target.accountRef, target.groupIdHex)?.isMessageDeleted(messageId) == true
}

/**
 * Text for a deleted message can never be saved, so its speech waits for Retry into the chat's draft, as when the edit
 * ends. Returns whether [target] was such an edit. A recording that still runs is only asked once it has finished.
 */
internal fun ConversationDictationController.leaveDeletedEdit(target: ConversationDictationTarget): Boolean {
    val messageId = target.editingMessageId?.takeIf { editedMessageDeleted(target) } ?: return false
    endMessageEditDictation(target.accountRef, target.groupIdHex, messageId, endedByUser = false, messageDeleted = true)
    return true
}

/**
 * Cancelling, saving or leaving an edit drops its text. Speech that the person had already finished, or that they never
 * chose to drop because the conversation was closed under them, waits for Retry into the chat's draft. Only a recording
 * that still runs while they end the edit themselves goes with it. The caller says whether [messageDeleted], because
 * the chat that knows can already be detached.
 */
internal fun ConversationDictationController.endMessageEditDictation(
    accountRef: String?,
    groupIdHex: String,
    messageId: String,
    endedByUser: Boolean = true,
    messageDeleted: Boolean = false,
    copiedToDraft: Boolean = false,
) {
    if (accountRef == null) return

    /** Whether this dictation was meant for the edit that just ended. */
    fun ConversationDictationTarget.ended(): Boolean {
        val sameEdit = editingMessageId == messageId
        return sameEdit && matchesConversation(accountRef, groupIdHex)
    }

    val disposition =
        when {
            copiedToDraft -> EditDisposition.Copied
            messageDeleted -> EditDisposition.Deleted
            else -> EditDisposition.Closed
        }
    keepFinishedEditRecordings(endedByUser, disposition) { it.ended() }
    discardFollowUps("edit_ended") { it.target.ended() }
    val target = state.target?.takeIf { it.ended() } ?: return
    val finished = finishRequested || state is ConversationDictationState.Failed
    if (finished || !endedByUser) keepEndedEditSpeech(target, disposition) else cancelSession()
}
