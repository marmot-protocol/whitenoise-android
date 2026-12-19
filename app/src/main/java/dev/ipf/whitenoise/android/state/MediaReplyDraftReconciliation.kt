package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex

private const val MAX_ROLLBACK_RECONCILE_ATTEMPTS = 3

/** Records SHA-256 fingerprints for every staged row so failure rollback and post-acceptance cleanup stay exact. */
internal fun stagedReplyFingerprints(rows: List<MessageDraftAttachmentFfi>): Map<String, StagedAttachmentFingerprint> =
    rows.associate { item ->
        item.id to
            StagedAttachmentFingerprint(
                fileName = item.fileName,
                mediaType = item.mediaType,
                byteCount = item.plaintext.size.toLong(),
                sha256 = sha256(item.plaintext).toHex(),
            )
    }

/**
 * Reconciles rewritten and synthetic staged attachment rows and any carried-over reply target after a concurrent
 * draft edit moved the revision. Preserves the newer text, any independently saved target, and any independently
 * changed attachments under a fresh revision check.
 */
@Suppress("ReturnCount") // Bounded CAS loop returns immediately once reconciled or nothing remains to undo.
internal fun MarmotInterface.reconcileTransformedReplyAttachments(
    account: String,
    staged: MediaReplyDraft,
): Boolean {
    val previous = staged.previous ?: return false
    if (staged.groupIdHex.isEmpty()) return false
    val previousIds = previous.mediaAttachments.mapTo(HashSet()) { it.id }
    val hasReconcilableChange =
        staged.rewrittenOriginals.isNotEmpty() ||
            staged.stagedAttachmentIds.any { it !in previousIds } ||
            staged.stagedReplyTarget != previous.replyToMessageIdHex
    if (!hasReconcilableChange) return false
    repeat(MAX_ROLLBACK_RECONCILE_ATTEMPTS) {
        val current = selectedMessageDraft(account, staged.groupIdHex)
        val draft = current.draft ?: return true
        try {
            val reconciled = buildReconciledRollbackInputs(account, current.revision, draft, staged, previousIds)
            val restoredTarget = restoredReplyTarget(draft, staged)
            if (reconciled == null && restoredTarget == draft.replyToMessageIdHex) return true
            val inputs =
                reconciled ?: draft.mediaAttachments.map { MessageDraftAttachmentInputFfi.Retained(it.id) }
            commitReconciledReplyDraft(account, current.revision, draft.content, restoredTarget, inputs)
            return true
        } catch (_: MarmotKitException.MessageDraftRevisionConflict) {
            // Another edit won the CAS race; reread and reverify our staged rows and reply target.
        }
    }
    return false
}

/**
 * Removes still-matching sent attachment rows (and any carried-over temporary reply target) after MDK accepts the
 * reply when a concurrent draft edit left a newer revision intact. Preserves the newer caption, any independently
 * saved reply target, and any independently changed or added attachments.
 */
@Suppress("ReturnCount") // Bounded CAS loop returns immediately once cleaned or nothing remains to remove.
internal fun MarmotInterface.consumeAcceptedReplyDraftAttachments(
    account: String,
    staged: MediaReplyDraft,
): Boolean {
    if (staged.groupIdHex.isEmpty()) return false
    repeat(MAX_ROLLBACK_RECONCILE_ATTEMPTS) {
        val current = selectedMessageDraft(account, staged.groupIdHex)
        val draft = current.draft ?: return false
        try {
            var removedAny = false
            val inputs =
                draft.mediaAttachments.map { descriptor ->
                    val expected = staged.stagedAttachmentFingerprints[descriptor.id]
                    val matchesSent =
                        expected != null &&
                            !descriptor.fileBacked &&
                            matchesFingerprint(account, current.revision, descriptor, expected)
                    if (matchesSent) {
                        removedAny = true
                        MessageDraftAttachmentInputFfi.Removed(descriptor.id)
                    } else {
                        MessageDraftAttachmentInputFfi.Retained(descriptor.id)
                    }
                }
            val restoredTarget = restoredReplyTarget(draft, staged)
            if (!removedAny && restoredTarget == draft.replyToMessageIdHex) return false
            commitReconciledReplyDraft(account, current.revision, draft.content, restoredTarget, inputs)
            return true
        } catch (_: MarmotKitException.MessageDraftRevisionConflict) {
            // Another edit won the CAS race; reread and reverify which sent rows still remain.
        }
    }
    return false
}

/** Builds rollback inputs restoring only rewritten or synthetic rows matching [staged]'s exact fingerprints. */
private fun MarmotInterface.buildReconciledRollbackInputs(
    account: String,
    revision: MessageDraftRevisionFfi,
    draft: SelectedMessageDraftContentFfi,
    staged: MediaReplyDraft,
    previousIds: Set<String>,
): List<MessageDraftAttachmentInputFfi>? {
    var changed = false
    val inputs =
        draft.mediaAttachments.map { descriptor ->
            val isTransformedRow = descriptor.id in staged.rewrittenOriginals || descriptor.id !in previousIds
            val expected = staged.stagedAttachmentFingerprints[descriptor.id]
            val matchesStaged =
                isTransformedRow &&
                    expected != null &&
                    !descriptor.fileBacked &&
                    matchesFingerprint(account, revision, descriptor, expected)
            if (!matchesStaged) {
                MessageDraftAttachmentInputFfi.Retained(descriptor.id)
            } else {
                changed = true
                staged.rewrittenOriginals[descriptor.id]
                    ?.let(MessageDraftAttachmentInputFfi::Inline)
                    ?: MessageDraftAttachmentInputFfi.Removed(descriptor.id)
            }
        }
    return inputs.takeIf { changed }
}

/** Restores the previous reply target only when [draft] still carries the target injected by this staging attempt. */
private fun restoredReplyTarget(
    draft: SelectedMessageDraftContentFfi,
    staged: MediaReplyDraft,
): String? {
    val previousTarget = staged.previous?.replyToMessageIdHex
    val carriedStagedTarget =
        staged.stagedReplyTarget != null &&
            staged.stagedReplyTarget != previousTarget &&
            draft.replyToMessageIdHex == staged.stagedReplyTarget
    return if (carriedStagedTarget) previousTarget else draft.replyToMessageIdHex
}

/** Saves reconciled draft inputs against [revision], or clears the draft when no text, reply, or attachment remains. */
private fun MarmotInterface.commitReconciledReplyDraft(
    account: String,
    revision: MessageDraftRevisionFfi,
    content: String,
    replyTarget: String?,
    inputs: List<MessageDraftAttachmentInputFfi>,
) {
    val noRemainingAttachments = inputs.all { it is MessageDraftAttachmentInputFfi.Removed }
    if (noRemainingAttachments && content.isBlank() && replyTarget == null) {
        clearMessageDraftIfRevision(account, revision)
    } else {
        saveMessageDraftInputsIfRevision(account, revision, content, replyTarget, inputs)
    }
}

/** Verifies [descriptor] still carries [expected]'s exact filename, MIME type, byte length, and SHA-256. */
private fun MarmotInterface.matchesFingerprint(
    account: String,
    revision: MessageDraftRevisionFfi,
    descriptor: SelectedMessageDraftAttachmentFfi,
    expected: StagedAttachmentFingerprint,
): Boolean {
    val sameDescriptor =
        descriptor.fileName == expected.fileName &&
            descriptor.mediaType == expected.mediaType &&
            descriptor.plaintextSize.toLong() == expected.byteCount
    return sameDescriptor &&
        messageDraftAttachmentIfRevision(account, revision, descriptor.id)?.let { body ->
            body.size.toLong() == expected.byteCount && sha256(body).toHex() == expected.sha256
        } == true
}
