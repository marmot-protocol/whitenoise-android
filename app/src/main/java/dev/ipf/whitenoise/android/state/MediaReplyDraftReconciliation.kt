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
import dev.ipf.whitenoise.android.media.editor.withDraftLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

private const val MAX_ROLLBACK_RECONCILE_ATTEMPTS = 3
private const val MAX_ACCEPTED_CLEANUP_ROUNDS = 3

/** Outcome of revision-checked post-acceptance sent-row cleanup. */
internal enum class ReplyDraftCleanupOutcome {
    /** At least one matching sent row or carried-over temporary target was removed. */
    CLEANED,

    /** The draft was already consumed or no longer holds any matching sent row or temporary target. */
    NOTHING_TO_CLEAN,

    /** Revision contention prevented committing cleanup within this attempt batch. */
    CONFLICT,
}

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
 * Reconciles rewritten and synthetic staged attachment rows, any carried-over transformed caption, and any
 * carried-over reply target after a concurrent draft edit moved the revision. Preserves newer user-edited text,
 * any independently saved target, and any independently changed attachments under a fresh revision check.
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
            staged.stagedContent != previous.content.trim() ||
            staged.stagedReplyTarget != previous.replyToMessageIdHex
    if (!hasReconcilableChange) return false
    repeat(MAX_ROLLBACK_RECONCILE_ATTEMPTS) {
        val current = selectedMessageDraft(account, staged.groupIdHex)
        val draft = current.draft ?: return true
        if (!draft.groupIdHex.equals(staged.groupIdHex, ignoreCase = true)) return false
        try {
            val reconciled = buildReconciledRollbackInputs(account, current.revision, draft, staged, previousIds)
            val restoredContent = restoredContent(draft, staged)
            val restoredTarget = restoredReplyTarget(draft, staged)
            val nothingToRestore =
                reconciled == null &&
                    restoredContent == draft.content &&
                    restoredTarget == draft.replyToMessageIdHex
            if (nothingToRestore) return true
            val inputs =
                reconciled ?: draft.mediaAttachments.map { MessageDraftAttachmentInputFfi.Retained(it.id) }
            commitReconciledReplyDraft(account, current.revision, restoredContent, restoredTarget, inputs)
            return true
        } catch (_: MarmotKitException.MessageDraftRevisionConflict) {
            // Another edit won the CAS race; reread and reverify our staged rows, caption, and reply target.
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
): ReplyDraftCleanupOutcome {
    if (staged.groupIdHex.isEmpty()) return ReplyDraftCleanupOutcome.NOTHING_TO_CLEAN
    if (staged.consumingRevision == null && staged.revision != null) {
        try {
            clearMessageDraftIfRevision(account, staged.revision)
            return ReplyDraftCleanupOutcome.CLEANED
        } catch (_: MarmotKitException.MessageDraftRevisionConflict) {
            // A concurrent edit moved the draft; fall through to selective sent-row cleanup.
        }
    }
    repeat(MAX_ROLLBACK_RECONCILE_ATTEMPTS) {
        val current = selectedMessageDraft(account, staged.groupIdHex)
        val draft = current.draft ?: return ReplyDraftCleanupOutcome.NOTHING_TO_CLEAN
        if (!draft.groupIdHex.equals(staged.groupIdHex, ignoreCase = true)) {
            return ReplyDraftCleanupOutcome.NOTHING_TO_CLEAN
        }
        try {
            var removedAny = false
            val inputs =
                draft.mediaAttachments.map { descriptor ->
                    val expected = staged.stagedAttachmentFingerprints[descriptor.id]
                    val matchesSent =
                        expected != null &&
                            matchesFingerprint(account, current.revision, descriptor, expected)
                    if (matchesSent) {
                        removedAny = true
                        MessageDraftAttachmentInputFfi.Removed(descriptor.id)
                    } else {
                        MessageDraftAttachmentInputFfi.Retained(descriptor.id)
                    }
                }
            val restoredTarget = restoredReplyTarget(draft, staged)
            if (!removedAny && restoredTarget == draft.replyToMessageIdHex) {
                return ReplyDraftCleanupOutcome.NOTHING_TO_CLEAN
            }
            commitReconciledReplyDraft(account, current.revision, draft.content, restoredTarget, inputs)
            return ReplyDraftCleanupOutcome.CLEANED
        } catch (_: MarmotKitException.MessageDraftRevisionConflict) {
            // Another edit won the CAS race; reread and reverify which sent rows still remain.
        }
    }
    return ReplyDraftCleanupOutcome.CONFLICT
}

/**
 * Runs post-acceptance cleanup serialized with local composer draft writes across bounded CAS rounds. If persistent
 * external contention prevents committing immediately, retains [staged] in [retainedConversationStates] so chat
 * reopen reconciles it before restoring attachments. A settled cleanup releases [staged]'s journal record. One left
 * unsettled keeps it, so a restart still removes what MDK accepted.
 */
internal suspend fun WhiteNoiseAppState.consumeAcceptedReplyDraftForConversation(
    account: String,
    groupIdHex: String,
    staged: MediaReplyDraft,
): ReplyDraftCleanupOutcome =
    withContext(NonCancellable) {
        var outcome = ReplyDraftCleanupOutcome.CONFLICT
        for (round in 0 until MAX_ACCEPTED_CLEANUP_ROUNDS) {
            val result =
                runCatchingCancellable {
                    messageDraftRepository.withDraftLock(account, groupIdHex) {
                        marmotIo { consumeAcceptedReplyDraftAttachments(account, staged) }
                    }
                }
            outcome =
                result.getOrElse { failure ->
                    appStateDebug(failure) { "reply draft post-acceptance cleanup failed" }
                    ReplyDraftCleanupOutcome.CONFLICT
                }
            if (outcome != ReplyDraftCleanupOutcome.CONFLICT) break
            if (round + 1 < MAX_ACCEPTED_CLEANUP_ROUNDS) yield()
        }
        when (outcome) {
            ReplyDraftCleanupOutcome.CLEANED -> {
                retainedConversationStates.finishAcceptedReplyCleanup(account, groupIdHex, staged)
                retainedConversationStates.recordNativeComposerCleanup(account, groupIdHex)
                releaseReplyDraftRecord(staged)
            }
            ReplyDraftCleanupOutcome.NOTHING_TO_CLEAN -> {
                retainedConversationStates.finishAcceptedReplyCleanup(account, groupIdHex, staged)
                releaseReplyDraftRecord(staged)
            }
            ReplyDraftCleanupOutcome.CONFLICT ->
                retainedConversationStates.enqueueAcceptedReplyCleanup(account, groupIdHex, staged)
        }
        outcome
    }

/** Drains any accepted-reply cleanups deferred by persistent revision contention before restoring the shelf. */
internal suspend fun WhiteNoiseAppState.reconcilePendingAcceptedReplyCleanups(
    account: String,
    groupIdHex: String,
) {
    retainedConversationStates.snapshotAcceptedReplyCleanups(account, groupIdHex).forEach { staged ->
        consumeAcceptedReplyDraftForConversation(account, groupIdHex, staged)
    }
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

/** Restores the previous source caption only when [draft] still holds the transformed caption staged by this send. */
private fun restoredContent(
    draft: SelectedMessageDraftContentFfi,
    staged: MediaReplyDraft,
): String {
    val previous = staged.previous ?: return draft.content
    val carriedTransformedCaption =
        staged.stagedContent != previous.content.trim() && draft.content == staged.stagedContent
    return if (carriedTransformedCaption) previous.content else draft.content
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

/** Verifies [descriptor] matches [expected], reading inline bytes only for non-file-backed rows. */
@Suppress("ReturnCount") // Descriptor mismatch and file-backed fast path return before reading inline bytes.
private fun MarmotInterface.matchesFingerprint(
    account: String,
    revision: MessageDraftRevisionFfi,
    descriptor: SelectedMessageDraftAttachmentFfi,
    expected: StagedAttachmentFingerprint,
): Boolean {
    val sameDescriptor =
        descriptor.fileBacked == expected.fileBacked &&
            descriptor.fileName == expected.fileName &&
            descriptor.mediaType == expected.mediaType &&
            descriptor.plaintextSize.toLong() == expected.byteCount
    if (!sameDescriptor) return false
    if (expected.fileBacked) return true
    return messageDraftAttachmentIfRevision(account, revision, descriptor.id)?.let { body ->
        body.size.toLong() == expected.byteCount && sha256(body).toHex() == expected.sha256
    } == true
}
