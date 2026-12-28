package dev.ipf.whitenoise.android.media.editor

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import kotlinx.coroutines.CancellationException

/**
 * Writes an attachment change against [base] and settles its editor session against what was saved. A re-read after
 * any non-cancellation gateway failure resolves whether the write committed, reading only the changed attachment's
 * body. The result's other inline attachments carry the bodies [base] read, which may be empty.
 */
@Suppress("TooGenericExceptionCaught")
internal fun commitDraftAttachmentMutation(
    gateway: MessageDraftGateway,
    editorSessions: EditorSessionStore,
    accountRef: String,
    groupIdHex: String,
    base: RevisionedMessageDraft,
    updatedAttachments: List<MessageDraftAttachmentFfi>,
    changedAttachment: MessageDraftAttachmentFfi,
    pendingSession: EditorAttachmentSession?,
    previousSession: EditorAttachmentSession?,
): MessageDraftMutationResult {
    if (pendingSession != null && !editorSessions.savePending(pendingSession)) {
        return MessageDraftMutationResult.SessionPersistenceFailed
    }
    val changedDigest = changedAttachment.editorDigest()
    return try {
        val saved =
            gateway.saveRevisioned(
                accountRef,
                groupIdHex,
                base,
                MessageDraftWrite(base.draft?.content.orEmpty(), base.draft?.replyToMessageIdHex, updatedAttachments),
            )
        finishAttachmentCommit(
            editorSessions = editorSessions,
            accountRef = accountRef,
            groupIdHex = groupIdHex,
            saved = saved,
            attachmentId = changedAttachment.id,
            changedDigest = changedDigest,
            pendingSession = pendingSession,
            previousSession = previousSession,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: Exception) {
        val changedBody = InlineBodies.Only(setOf(changedAttachment.id))
        val reread = authoritativeDraft(gateway, accountRef, groupIdHex, changedBody).getOrNull()
        val committed =
            reread?.mediaAttachments?.any {
                it.id == changedAttachment.id && it.editorDigest() == changedDigest
            } == true
        if (committed) {
            finishAttachmentCommit(
                editorSessions = editorSessions,
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                saved = requireNotNull(reread),
                attachmentId = changedAttachment.id,
                changedDigest = changedDigest,
                pendingSession = pendingSession,
                previousSession = previousSession,
            )
        } else {
            if (pendingSession != null) {
                editorSessions.discardPending(accountRef, groupIdHex, changedAttachment.id)
            }
            MessageDraftMutationResult.Failure(cause)
        }
    }
}

/** Promotes the editor session when [saved] holds the changed attachment's bytes, and fails the mutation otherwise. */
private fun finishAttachmentCommit(
    editorSessions: EditorSessionStore,
    accountRef: String,
    groupIdHex: String,
    saved: MessageDraftFfi,
    attachmentId: String,
    changedDigest: String,
    pendingSession: EditorAttachmentSession?,
    previousSession: EditorAttachmentSession?,
): MessageDraftMutationResult {
    val savedMatches =
        saved.mediaAttachments.any { it.id == attachmentId && it.editorDigest() == changedDigest }
    if (!savedMatches) {
        if (pendingSession != null) {
            editorSessions.discardPending(accountRef, groupIdHex, attachmentId)
        }
        return MessageDraftMutationResult.Failure(
            IllegalStateException("Saved draft did not contain the committed attachment"),
        )
    }
    val recoveryPending =
        pendingSession != null &&
            editorSessions.promote(accountRef, groupIdHex, attachmentId, changedDigest) == null
    return MessageDraftMutationResult.Success(
        draft = saved,
        previousEditorSession = previousSession,
        editorSessionRecoveryPending = recoveryPending,
    )
}
