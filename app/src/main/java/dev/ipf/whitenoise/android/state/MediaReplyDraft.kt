package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Matched staged attachment IDs in outgoing order plus original native rows whose staged bytes or names changed. */
internal data class MatchedReplyDraftAttachments(
    val ids: List<String>,
    val rewrittenOriginals: Map<String, MessageDraftAttachmentFfi>,
)

/** Revision-bound fingerprint of a staged attachment row for rollback reconciliation and post-acceptance cleanup. */
internal data class StagedAttachmentFingerprint(
    val fileName: String,
    val mediaType: String,
    val byteCount: Long,
    val sha256: String,
)

/** The exact inserted revision, staged IDs, replaced composer state, and fingerprints of staged attachment rows. */
internal data class MediaReplyDraft(
    val revision: MessageDraftRevisionFfi,
    val previous: SelectedMessageDraftContentFfi?,
    val stagedAttachmentIds: List<String>,
    val rewrittenOriginals: Map<String, MessageDraftAttachmentFfi> = emptyMap(),
    val stagedContent: String = previous?.content?.trim().orEmpty(),
    val stagedReplyTarget: String? = previous?.replyToMessageIdHex,
    val groupIdHex: String = previous?.groupIdHex.orEmpty(),
    val stagedAttachmentFingerprints: Map<String, StagedAttachmentFingerprint> = emptyMap(),
) {
    /** Whether staging altered the pre-existing composer draft's text, reply target, filenames, bytes, or IDs. */
    val transformedPreviousDraft: Boolean
        get() =
            previous != null &&
                (
                    rewrittenOriginals.isNotEmpty() ||
                        stagedAttachmentIds.size != previous.mediaAttachments.size ||
                        stagedAttachmentIds.toSet() != previous.mediaAttachments.mapTo(HashSet()) { it.id } ||
                        stagedContent != previous.content.trim() ||
                        stagedReplyTarget != previous.replyToMessageIdHex
                )
}

/**
 * Stages a reply only into an empty slot or the exact media already selected by this composer.
 * [draftCaption] carries the pre-transform composer text before translation or agent auto-addressing so a
 * transformed outgoing [caption] still matches the saved draft without weakening genuine draft-conflict protection.
 * The opaque revision is retained by the send: upload completion must never select a newer draft.
 * A conflicting draft is left intact so the caller can keep the recording and reply choice.
 */
@Suppress("LongParameterList") // Account, group, target, outgoing caption, picks, and pre-transform draft text.
internal fun MarmotInterface.stageMediaReply(
    account: String,
    group: String,
    target: String,
    caption: String?,
    attachments: List<PendingAttachment>,
    draftCaption: String? = caption,
): MediaReplyDraft? {
    val selected = selectedMessageDraft(account, group)
    val draft = selected.draft
    val matched = matchReplyDraftAttachments(account, selected, attachments)
    val emptySlot = draft == null || (draft.content.isBlank() && draft.mediaAttachments.isEmpty())
    val savedContent = draft?.content?.trim().orEmpty()
    val expectedDraftCaption = draftCaption.orEmpty().trim()
    val outgoingCaption = caption.orEmpty().trim()
    val matchingCaption = savedContent == expectedDraftCaption
    val conflictingContent = !emptySlot && (matched == null || !matchingCaption)
    val conflictingReply = draft?.replyToMessageIdHex != null && draft.replyToMessageIdHex != target
    if (conflictingContent || conflictingReply) return null
    val staged =
        attachments.mapIndexed { index, attachment ->
            MessageDraftAttachmentFfi(
                id =
                    matched?.ids?.get(index) ?: java.util.UUID
                        .randomUUID()
                        .toString(),
                fileName = attachment.fileName,
                mediaType = attachment.mediaType,
                plaintext = attachment.plaintextBytes,
                dim = attachment.dim,
                thumbhash = attachment.thumbhash,
                durationSeconds = null,
                waveformSamples = emptyList(),
            )
        }
    val revision = saveMessageDraftIfRevision(account, selected.revision, outgoingCaption, target, staged).revision
    val rewritten = matched?.rewrittenOriginals.orEmpty()
    val fingerprints = stagedReplyFingerprints(staged)
    return MediaReplyDraft(
        revision = revision,
        previous = draft,
        stagedAttachmentIds = staged.map { it.id },
        rewrittenOriginals = rewritten,
        stagedContent = outgoingCaption,
        stagedReplyTarget = target,
        groupIdHex = group,
        stagedAttachmentFingerprints = fingerprints,
    )
}

/**
 * Restores this abandoned staging revision, preserving any edit that superseded it. When a concurrent text edit
 * moved the revision while transformed or synthetic attachment rows from this staging remain untouched, reconciles
 * only those matching rows under a fresh CAS while keeping the newer text and reply intact.
 */
internal fun MarmotInterface.rollbackStagedMediaReply(
    account: String,
    staged: MediaReplyDraft,
) {
    val previous = staged.previous
    if (previous == null) {
        clearMessageDraftIfRevision(account, staged.revision)
        return
    }
    val previousIds = previous.mediaAttachments.mapTo(HashSet()) { it.id }
    val restored =
        previous.mediaAttachments.map { descriptor ->
            staged.rewrittenOriginals[descriptor.id]
                ?.let(MessageDraftAttachmentInputFfi::Inline)
                ?: MessageDraftAttachmentInputFfi.Retained(descriptor.id)
        }
    val removed =
        staged.stagedAttachmentIds
            .distinct()
            .filterNot { it in previousIds }
            .map { MessageDraftAttachmentInputFfi.Removed(it) }
    try {
        saveMessageDraftInputsIfRevision(
            account,
            staged.revision,
            previous.content,
            previous.replyToMessageIdHex,
            restored + removed,
        )
    } catch (conflict: MarmotKitException.MessageDraftRevisionConflict) {
        if (!reconcileTransformedReplyAttachments(account, staged)) throw conflict
    }
}

/**
 * Restores a transformed composer draft after a definite pre-acceptance failure, guarded by the staged revision so
 * any newer draft edit stays intact while the failed bubble keeps its independent Retry snapshot.
 */
internal suspend fun ConversationController.rollbackTransformedReplyDraft(
    account: String,
    retained: RetainedMediaUpload,
) {
    val staged = retained.takeStagedReplyDraft() ?: return
    if (!staged.transformedPreviousDraft) return
    withContext(NonCancellable) {
        runCatchingCancellable { appState.marmotIo { rollbackStagedMediaReply(account, staged) } }
            .onSuccess { appState.retainedConversationStates.recordNativeComposerCleanup(account, group.groupIdHex) }
            .onFailure { appStateDebug(it) { "reply draft pre-acceptance rollback failed" } }
    }
}

/**
 * Removes still-matching sent rows (and any carried-over temporary reply target) after MDK accepts the reply when
 * a concurrent draft edit prevented MDK from consuming the staged revision directly.
 */
internal suspend fun ConversationController.consumeAcceptedReplyDraft(
    account: String,
    staged: MediaReplyDraft,
) {
    withContext(NonCancellable) {
        runCatchingCancellable { appState.marmotIo { consumeAcceptedReplyDraftAttachments(account, staged) } }
            .onSuccess { cleaned ->
                if (cleaned) {
                    appState.retainedConversationStates.recordNativeComposerCleanup(account, group.groupIdHex)
                }
            }.onFailure { appStateDebug(it) { "reply draft post-acceptance cleanup failed" } }
    }
}

/** Gets the staged revision even when the caller cancels, so the admission guard can roll it back. */
internal suspend fun ConversationController.prepareQueuedMediaReply(
    account: String,
    target: String,
    caption: String?,
    attachments: List<PendingAttachment>,
    draftCaption: String? = caption,
): MediaReplyDraft? {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        runCatchingCancellable {
            appState.marmotIo { stageMediaReply(account, group.groupIdHex, target, caption, attachments, draftCaption) }
        }.getOrNull()
    }
}

/** What a queued send admits through: its reply staged in the composer draft, or none for a send that is no reply. */
internal class QueuedMediaSource(
    val reply: MediaReplyDraft?,
)

/** Builds the retained upload for this admitted source, keeping staging metadata through acceptance or rollback. */
internal fun QueuedMediaSource.retainedUpload(
    attachments: List<PendingAttachment>,
    caption: String?,
    replyTarget: String?,
    replyVersion: Long,
): RetainedMediaUpload =
    RetainedMediaUpload(
        attachments = attachments,
        caption = caption,
        replyTarget = replyTarget,
        replyRevision = reply?.revision,
        replyVersion = replyVersion,
        stagedReplyDraft = reply,
    )

/**
 * Stages [target]'s reply into the composer draft when [stageReplyInDraft] is true and the send is a reply, then
 * commits the send's source. Voice notes and contact cards pass `stageReplyInDraft = false` so they never contend with
 * the composer draft (#4902). Returns null when the send may not be queued, having told the user when the draft held
 * something else.
 */
@Suppress("LongParameterList") // The reply's target, captions, picks, draft mode, and the caller's two owner checks.
internal suspend fun ConversationController.admitMediaSource(
    account: String,
    target: String?,
    caption: String?,
    attachments: List<PendingAttachment>,
    canQueue: () -> Boolean,
    beforeQueue: () -> Boolean,
    stageReplyInDraft: Boolean,
    draftCaption: String? = caption,
): QueuedMediaSource? {
    val reply =
        if (stageReplyInDraft) {
            target?.let { prepareQueuedMediaReply(account, it, caption, attachments, draftCaption) }
        } else {
            null
        }
    val replyStagingFailed = stageReplyInDraft && target != null && reply == null
    if (replyStagingFailed) appState.present(R.string.media_reply_draft_conflict)
    val committed = !replyStagingFailed && commitQueuedMediaSource(account, reply, canQueue, beforeQueue)
    return QueuedMediaSource(reply).takeIf { committed }
}

/** Rechecks the owner before retiring the source and rolls back this attempt's revision on any refusal. */
internal suspend fun ConversationController.commitQueuedMediaSource(
    account: String,
    reply: MediaReplyDraft?,
    canQueue: () -> Boolean,
    beforeQueue: () -> Boolean,
): Boolean {
    if (currentCoroutineContext().isActive && canQueueMediaForAccount(account, canQueue) && beforeQueue()) return true
    if (reply != null) {
        withContext(NonCancellable) {
            runCatchingCancellable { appState.marmotIo { rollbackStagedMediaReply(account, reply) } }
                .onSuccess {
                    appState.retainedConversationStates.recordNativeComposerCleanup(account, group.groupIdHex)
                }.onFailure { appStateDebug(it) { "voice queue reply staging rollback failed" } }
        }
    }
    return false
}
