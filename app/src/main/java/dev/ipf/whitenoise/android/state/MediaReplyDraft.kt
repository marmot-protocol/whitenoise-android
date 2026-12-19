package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** The exact inserted revision, its staged attachment IDs, and the composer state it replaced. */
internal data class MediaReplyDraft(
    val revision: MessageDraftRevisionFfi,
    val previous: SelectedMessageDraftContentFfi?,
    val stagedAttachmentIds: List<String>,
)

/**
 * Stages a reply only into an empty slot or the exact media already selected by this composer.
 * [draftCaption] carries the pre-address composer text before agent auto-addressing so a transformed outgoing
 * [caption] still matches the saved draft without weakening genuine draft-conflict protection.
 * The opaque revision is retained by the send: upload completion must never select a newer draft.
 * A conflicting draft is left intact so the caller can keep the recording and reply choice.
 */
@Suppress("LongParameterList") // Account, group, target, outgoing caption, picks, and pre-address draft text.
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
    val matchedAttachmentIds = matchingReplyDraftAttachmentIds(account, selected, attachments)
    val emptySlot = draft == null || (draft.content.isBlank() && draft.mediaAttachments.isEmpty())
    // Sending trims the caption and may prepend the chat's chosen agent mention; match the pre-address composer text
    // (or the already-staged outgoing text after a failed attempt) while still rejecting genuine concurrent edits.
    val savedContent = draft?.content?.trim().orEmpty()
    val expectedDraftCaption = draftCaption.orEmpty().trim()
    val outgoingCaption = caption.orEmpty().trim()
    val matchingCaption = savedContent == expectedDraftCaption || savedContent == outgoingCaption
    val conflictingContent = !emptySlot && (matchedAttachmentIds == null || !matchingCaption)
    val conflictingReply = draft?.replyToMessageIdHex != null && draft.replyToMessageIdHex != target
    if (conflictingContent || conflictingReply) return null
    val staged =
        attachments.mapIndexed { index, attachment ->
            MessageDraftAttachmentFfi(
                id =
                    matchedAttachmentIds?.get(index) ?: java.util.UUID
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
    return MediaReplyDraft(revision, draft, staged.map { it.id })
}

/** Restores only this abandoned staging revision, preserving any edit that superseded it. */
internal fun MarmotInterface.rollbackStagedMediaReply(
    account: String,
    staged: MediaReplyDraft,
) {
    val previous = staged.previous
    if (previous == null) {
        clearMessageDraftIfRevision(account, staged.revision)
    } else {
        val previousIds = previous.mediaAttachments.mapTo(HashSet()) { it.id }
        val retained = previous.mediaAttachments.map { MessageDraftAttachmentInputFfi.Retained(it.id) }
        val removed =
            staged.stagedAttachmentIds
                .distinct()
                .filterNot { it in previousIds }
                .map { MessageDraftAttachmentInputFfi.Removed(it) }
        saveMessageDraftInputsIfRevision(
            account,
            staged.revision,
            previous.content,
            previous.replyToMessageIdHex,
            retained + removed,
        )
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
                .onFailure { appStateDebug(it) { "voice queue reply staging rollback failed" } }
        }
    }
    return false
}

/**
 * Maps each outgoing pick to a distinct native attachment using revision-bound bytes and metadata.
 * Picker staging order can differ from send order; consuming matches preserves distinct occurrences.
 * Repeated picks of the same composer document share one native `document-*` draft attachment, so
 * extra occurrences backed by that already-matched document receive fresh `document-*` IDs for staging.
 */
@Suppress("ReturnCount") // Distinct fail-closed gates keep unreadable, file-backed, or conflicting drafts intact.
private fun MarmotInterface.matchingReplyDraftAttachmentIds(
    account: String,
    selected: SelectedMessageDraftFfi,
    attachments: List<PendingAttachment>,
): List<String>? {
    val descriptors = selected.draft?.mediaAttachments ?: return null
    // A reply holds its picks in memory, so a file-backed draft attachment is never one of them; MDK also
    // refuses to read one whole.
    val distinctIds = descriptors.map { it.id }.distinct().size == descriptors.size
    if (descriptors.any { it.fileBacked } || !distinctIds || descriptors.size > attachments.size) return null
    val remaining = attachments.withIndex().toMutableList()
    val matches = arrayOfNulls<String>(attachments.size)
    val matchedById = HashMap<String, Pair<SelectedMessageDraftAttachmentFfi, ByteArray?>>(descriptors.size)
    for (descriptor in descriptors) {
        val bytes = messageDraftAttachmentIfRevision(account, selected.revision, descriptor.id)
        val index = nextMatchingIndex(descriptor, remaining, bytes)
        if (index < 0) return null
        val matched = remaining.removeAt(index)
        matches[matched.index] = descriptor.id
        matchedById[descriptor.id] = descriptor to bytes
    }
    for (duplicate in remaining) {
        val sharedId = duplicate.value.nativeDraftAttachmentId ?: return null
        if (!sharedId.isComposerDocumentAttachmentId()) return null
        val (descriptor, bytes) = matchedById[sharedId] ?: return null
        if (!descriptor.matches(duplicate.value, bytes)) return null
        matches[duplicate.index] = DOCUMENT_ATTACHMENT_ID_PREFIX + java.util.UUID.randomUUID()
    }
    return matches.takeIf { it.all { id -> id != null } }?.filterNotNull()
}

/** Prefers an outgoing pick explicitly bound to [descriptor]'s native ID before falling back to content match. */
private fun nextMatchingIndex(
    descriptor: SelectedMessageDraftAttachmentFfi,
    remaining: List<IndexedValue<PendingAttachment>>,
    bytes: ByteArray?,
): Int {
    val exactId =
        remaining.indexOfFirst {
            it.value.nativeDraftAttachmentId == descriptor.id && descriptor.matches(it.value, bytes)
        }
    return if (exactId >= 0) exactId else remaining.indexOfFirst { descriptor.matches(it.value, bytes) }
}

/** A same-name replacement or a metadata edit cannot be mistaken for a reordered original pick. */
private fun SelectedMessageDraftAttachmentFfi.matches(
    attachment: PendingAttachment,
    bytes: ByteArray?,
): Boolean {
    val sameMetadata =
        fileName == attachment.fileName && mediaType == attachment.mediaType && dim == attachment.dim
    return sameMetadata && thumbhash == attachment.thumbhash && bytes != null && matchesBody(attachment, bytes)
}

/** Matches exact bytes, or the pre-scrub native draft body remembered when send preparation cleaned a copy. */
private fun SelectedMessageDraftAttachmentFfi.matchesBody(
    attachment: PendingAttachment,
    bytes: ByteArray,
): Boolean =
    bytes.contentEquals(attachment.plaintextBytes) ||
        attachment.nativeDraftBody?.let { remembered ->
            id == attachment.nativeDraftAttachmentId &&
                bytes.size.toLong() == remembered.byteCount &&
                sha256(bytes).toHex() == remembered.sha256
        } == true
