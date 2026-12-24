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

/** Writes text into the target's draft or open edit unless it changed since [expectedRevision]. */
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
            ?.takeIf { it.contentGeneration == expectedRevision }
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
    val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    completionRevisions[key] = (completionRevisions[key] ?: 0) + 1
}

/** Send publishes a message, which an edit never does; Cancel, Paste and Send belong to a waiting recording first. */
internal val ConversationDictationController.sendOffered: Boolean
    get() = (followUp.pending?.target ?: state.target)?.editingMessageId == null

/** Whether the target's edit is still open, or null while its conversation is unmounted. */
internal fun ConversationDictationController.messageEditOpen(target: ConversationDictationTarget): Boolean? =
    mountedEdits(target.accountRef, target.groupIdHex)?.let { it.messageId == target.editingMessageId }

/** Cancelling, saving or leaving an edit drops its text, so a dictation meant for it has nowhere to go. */
internal fun ConversationDictationController.endMessageEditDictation(
    accountRef: String?,
    groupIdHex: String,
    messageId: String,
) {
    if (accountRef == null) return

    /** Whether this dictation was meant for the edit that just ended. */
    fun ConversationDictationTarget.ended(): Boolean {
        val sameEdit = editingMessageId == messageId
        return sameEdit && matchesConversation(accountRef, groupIdHex)
    }

    discardFollowUps("edit_ended") { it.target.ended() }
    val key = ConversationDictationKey.from(accountRef, groupIdHex)
    if (parkedRecoveries[key]?.failure?.target?.ended() == true) parkedRecoveries.remove(key)?.audio?.discard()
    if (state.target?.ended() == true) cancelSession()
}
