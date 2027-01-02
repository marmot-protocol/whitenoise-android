package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.withDraftLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Matched staged attachment IDs in outgoing order, original native inline rows whose staged bytes or names changed,
 * and native draft descriptors retained untouched by ID (stored files and unchanged/spilled inline rows).
 */
internal data class MatchedReplyDraftAttachments(
    val ids: List<String?>,
    val rewrittenOriginals: Map<String, MessageDraftAttachmentFfi>,
    val retainedDescriptors: Map<String, SelectedMessageDraftAttachmentFfi> = emptyMap(),
    val retainedInlineFingerprints: Map<String, StagedAttachmentFingerprint> = emptyMap(),
)

/** Revision-bound fingerprint of a staged attachment row for rollback reconciliation and post-acceptance cleanup. */
internal data class StagedAttachmentFingerprint(
    val fileName: String,
    val mediaType: String,
    val byteCount: Long,
    val sha256: String,
    val fileBacked: Boolean = false,
)

/**
 * The exact inserted revision, staged IDs, replaced composer state, and fingerprints of staged attachment rows.
 * [stagedSave] names the draft save the reply was staged into, and [cleanupRecordId] the journal record that lets a
 * restart remove what MDK accepted if the process stops before Android's own cleanup.
 */
internal data class MediaReplyDraft(
    val revision: MessageDraftRevisionFfi?,
    val previous: SelectedMessageDraftContentFfi?,
    val stagedAttachmentIds: List<String>,
    val rewrittenOriginals: Map<String, MessageDraftAttachmentFfi> = emptyMap(),
    val stagedContent: String = previous?.content.orEmpty(),
    val stagedReplyTarget: String? = previous?.replyToMessageIdHex,
    val groupIdHex: String = previous?.groupIdHex.orEmpty(),
    val stagedAttachmentFingerprints: Map<String, StagedAttachmentFingerprint> = emptyMap(),
    val consumingRevision: MessageDraftRevisionFfi? = revision,
    val stagedSave: DraftSaveStamp? = null,
    val cleanupRecordId: String? = null,
) {
    /** Whether staging altered the pre-existing composer draft's text, reply target, filenames, bytes, or IDs. */
    val transformedPreviousDraft: Boolean
        get() =
            previous != null &&
                (
                    rewrittenOriginals.isNotEmpty() ||
                        stagedAttachmentIds.size != previous.mediaAttachments.size ||
                        stagedAttachmentIds.toSet() != previous.mediaAttachments.mapTo(HashSet()) { it.id } ||
                        stagedContent != previous.content ||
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
    val outgoingCaption = caption.orEmpty()
    val matchingCaption = savedContent == expectedDraftCaption
    val conflictingContent = !emptySlot && (matched == null || !matchingCaption)
    val conflictingReply = draft?.replyToMessageIdHex != null && draft.replyToMessageIdHex != target
    if (conflictingContent || conflictingReply) return null
    return if (attachments.any { it.isFileBacked }) {
        stageFileBackedMediaReply(account, group, selected, target, outgoingCaption, attachments, matched)
    } else {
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
        val saved = saveMessageDraftIfRevision(account, selected.revision, outgoingCaption, target, staged)
        MediaReplyDraft(
            revision = saved.revision,
            previous = draft,
            stagedAttachmentIds = staged.map { it.id },
            rewrittenOriginals = matched?.rewrittenOriginals.orEmpty(),
            stagedContent = outgoingCaption,
            stagedReplyTarget = target,
            groupIdHex = group,
            stagedAttachmentFingerprints = stagedReplyFingerprints(staged),
            stagedSave = saved.draft?.saveStamp,
        )
    }
}

/**
 * Stages a reply containing at least one file-backed attachment without loading file bodies into memory or writing
 * empty inline rows. A null native draft needs no write; an existing draft keeps stored files via `Retained(id)`.
 */
@Suppress("LongParameterList") // Account, group, selected draft, reply target, caption, picks, and matched rows.
private fun MarmotInterface.stageFileBackedMediaReply(
    account: String,
    group: String,
    selected: SelectedMessageDraftFfi,
    target: String,
    outgoingCaption: String,
    attachments: List<PendingAttachment>,
    matched: MatchedReplyDraftAttachments?,
): MediaReplyDraft {
    val draft =
        selected.draft
            ?: return MediaReplyDraft(
                revision = null,
                previous = null,
                stagedAttachmentIds = emptyList(),
                stagedContent = outgoingCaption,
                stagedReplyTarget = null,
                groupIdHex = group,
            )
    val plan = buildFileBackedReplyInputs(attachments, matched)
    val draftAlreadyMatches =
        draft.content == outgoingCaption &&
            draft.replyToMessageIdHex == target &&
            plan.inlineRows.isEmpty() &&
            draft.mediaAttachments.map { it.id } == plan.stagedIds
    val saved =
        if (draftAlreadyMatches) {
            selected
        } else {
            saveMessageDraftInputsIfRevision(account, selected.revision, outgoingCaption, target, plan.inputs)
        }
    val revision = saved.revision
    val canConsumeOnAdmission =
        plan.stagedIds.size == attachments.size &&
            attachments.all { (it.draftFile != null && it.nativeDraftFileName == null) || !it.isFileBacked }
    return MediaReplyDraft(
        revision = revision,
        previous = draft,
        stagedAttachmentIds = plan.stagedIds,
        rewrittenOriginals = matched?.rewrittenOriginals.orEmpty(),
        stagedContent = outgoingCaption,
        stagedReplyTarget = target,
        groupIdHex = group,
        stagedAttachmentFingerprints = plan.fingerprints(matched),
        consumingRevision = revision.takeIf { canConsumeOnAdmission },
        stagedSave = saved.draft?.saveStamp,
    )
}

/** Planned `saveMessageDraftInputsIfRevision` inputs and staged IDs for a file-backed reply. */
private class FileBackedReplyInputPlan(
    inputs: List<MessageDraftAttachmentInputFfi>,
    inlineRows: List<MessageDraftAttachmentFfi>,
    stagedIds: List<String>,
) {
    val inputs: List<MessageDraftAttachmentInputFfi> = inputs
    val inlineRows: List<MessageDraftAttachmentFfi> = inlineRows
    val stagedIds: List<String> = stagedIds

    /** Combines fingerprints for written inline rows, retained inline rows, and retained stored files. */
    fun fingerprints(matched: MatchedReplyDraftAttachments?): Map<String, StagedAttachmentFingerprint> {
        val storedFingerprints =
            matched
                ?.retainedDescriptors
                .orEmpty()
                .filterValues { it.fileBacked }
                .mapValues { (_, desc) ->
                    StagedAttachmentFingerprint(
                        fileName = desc.fileName,
                        mediaType = desc.mediaType,
                        byteCount = desc.plaintextSize.toLong(),
                        sha256 = "",
                        fileBacked = true,
                    )
                }
        return stagedReplyFingerprints(inlineRows) + matched?.retainedInlineFingerprints.orEmpty() + storedFingerprints
    }
}

/** Builds `Retained` and `Inline` inputs for a file-backed reply, omitting unstaged file-backed picks. */
private fun buildFileBackedReplyInputs(
    attachments: List<PendingAttachment>,
    matched: MatchedReplyDraftAttachments?,
): FileBackedReplyInputPlan {
    val retainedDescriptors = matched?.retainedDescriptors.orEmpty()
    val emittedRetained = HashSet<String>()
    val inputs = mutableListOf<MessageDraftAttachmentInputFfi>()
    val inlineRows = mutableListOf<MessageDraftAttachmentFfi>()
    val stagedIds = mutableListOf<String>()
    attachments.forEachIndexed { index, attachment ->
        val matchedId = matched?.ids?.get(index)
        if (matchedId != null && matchedId in retainedDescriptors) {
            if (emittedRetained.add(matchedId)) {
                inputs += MessageDraftAttachmentInputFfi.Retained(matchedId)
                stagedIds += matchedId
            }
        } else if (!attachment.isFileBacked) {
            val id = matchedId ?: UUID.randomUUID().toString()
            val row =
                MessageDraftAttachmentFfi(
                    id = id,
                    fileName = attachment.fileName,
                    mediaType = attachment.mediaType,
                    plaintext = attachment.plaintextBytes,
                    dim = attachment.dim,
                    thumbhash = attachment.thumbhash,
                    durationSeconds = null,
                    waveformSamples = emptyList(),
                )
            inputs += MessageDraftAttachmentInputFfi.Inline(row)
            inlineRows += row
            stagedIds += id
        }
    }
    return FileBackedReplyInputPlan(inputs, inlineRows, stagedIds)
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
    val revision = staged.revision ?: return
    val previous = staged.previous
    if (previous == null) {
        clearMessageDraftIfRevision(account, revision)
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
            revision,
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
    val staged = retained.takeStagedReplyForRollback() ?: return
    if (!staged.transformedPreviousDraft) return
    withContext(NonCancellable) {
        runCatchingCancellable {
            appState.messageDraftRepository.withDraftLock(account, group.groupIdHex) {
                appState.marmotIo { rollbackStagedMediaReply(account, staged) }
            }
        }.onSuccess { appState.retainedConversationStates.recordNativeComposerCleanup(account, group.groupIdHex) }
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
    appState.consumeAcceptedReplyDraftForConversation(account, group.groupIdHex, staged)
}

/**
 * A closed composer already owns the saved rows. Snapshot their original fingerprints for accepted-send cleanup
 * without writing a translated caption or reply target that MDK could migrate before admission. The detached
 * destination supplies its own group-bound revision, independent of draft consumption.
 */
@Suppress("ReturnCount", "LongParameterList") // Check ownership, saved caption, target and rows before queueing.
private fun MarmotInterface.captureDetachedReply(
    account: String,
    group: String,
    target: String,
    attachments: List<PendingAttachment>,
    draftCaption: String?,
    destination: DetachedAlbumDestination,
): MediaReplyDraft? {
    val selected = selectedMessageDraft(account, group)
    val draft = selected.draft ?: return null
    if (!destination.ownsDraft(draft.groupIdHex)) return null
    val sameTarget = draft.replyToMessageIdHex == null || draft.replyToMessageIdHex == target
    if (!sameTarget || draft.content.trim() != draftCaption.orEmpty().trim()) return null
    val matched = matchReplyDraftAttachments(account, selected, attachments) ?: return null
    val originals = stagedReplyFingerprints(matched.rewrittenOriginals.values.toList())
    val fingerprints = buildFileBackedReplyInputs(attachments, matched).fingerprints(matched) + originals
    val ids = draft.mediaAttachments.map { it.id }
    if (ids.isEmpty() || fingerprints.keys != ids.toSet()) return null
    return MediaReplyDraft(
        revision = selected.revision,
        previous = draft,
        stagedAttachmentIds = ids,
        stagedAttachmentFingerprints = fingerprints,
        consumingRevision = null,
        stagedSave = draft.saveStamp,
    )
}

/** Gets the staged revision even when the caller cancels, so the admission guard can roll it back. */
@Suppress("LongParameterList") // Captured account, target, captions, picks and optional detached owner.
internal suspend fun ConversationController.prepareQueuedMediaReply(
    account: String,
    target: String,
    caption: String?,
    attachments: List<PendingAttachment>,
    draftCaption: String? = caption,
    detachedReply: DetachedAlbumDestination? = null,
): MediaReplyDraft? {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        runCatchingCancellable {
            appState.marmotIo {
                if (detachedReply != null) {
                    captureDetachedReply(account, group.groupIdHex, target, attachments, draftCaption, detachedReply)
                } else {
                    stageMediaReply(account, group.groupIdHex, target, caption, attachments, draftCaption)
                }
            }
        }.getOrNull()
    }
}

/** What a queued send admits through: its reply staged in the composer draft, or none for a send that is no reply. */
internal class QueuedMediaSource(
    val reply: MediaReplyDraft?,
    val detachedReply: DetachedAlbumDestination?,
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
        replyRevision = reply?.consumingRevision,
        replyVersion = replyVersion,
        stagedReplyDraft = reply,
    ).also { retained ->
        retained.detachedAlbum = detachedReply
        if (detachedReply != null) retained.retainStagedReplyForAcceptanceOnly()
    }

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
    beforeQueue: suspend (() -> Boolean) -> Boolean,
    stageReplyInDraft: Boolean,
    draftCaption: String? = caption,
    detachedReply: DetachedAlbumDestination? = null,
): QueuedMediaSource? {
    val reply =
        if (stageReplyInDraft) {
            target?.let { prepareQueuedMediaReply(account, it, caption, attachments, draftCaption, detachedReply) }
        } else {
            null
        }
    val replyStagingFailed = stageReplyInDraft && target != null && reply == null
    if (replyStagingFailed && detachedReply?.redirectedBeforeClaim == null) {
        appState.present(R.string.media_reply_draft_conflict)
    }
    val rollback = reply.takeIf { detachedReply == null }
    val committed = !replyStagingFailed && commitQueuedMediaSource(account, rollback, canQueue, beforeQueue)
    return QueuedMediaSource(reply, detachedReply).takeIf { committed }
}

/** Rechecks the owner before retiring the source and rolls back this attempt's revision on any refusal. */
internal suspend fun ConversationController.commitQueuedMediaSource(
    account: String,
    reply: MediaReplyDraft?,
    canQueue: () -> Boolean,
    beforeQueue: suspend (() -> Boolean) -> Boolean,
): Boolean {
    val context = currentCoroutineContext()
    val stillCurrent = { context.isActive && canQueueMediaForAccount(account, canQueue) }
    var committed = false
    try {
        committed = stillCurrent() && beforeQueue(stillCurrent)
        return committed
    } finally {
        if (!committed && reply != null) {
            withContext(NonCancellable) {
                runCatchingCancellable { appState.marmotIo { rollbackStagedMediaReply(account, reply) } }
                    .onSuccess {
                        appState.retainedConversationStates.recordNativeComposerCleanup(account, group.groupIdHex)
                    }.onFailure { appStateDebug(it) { "voice queue reply staging rollback failed" } }
            }
        }
    }
}
