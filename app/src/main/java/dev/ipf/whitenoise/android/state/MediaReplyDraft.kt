package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.R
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
 * The opaque revision is retained by the send: upload completion must never select a newer draft.
 * A conflicting draft is left intact so the caller can keep the recording and reply choice.
 */
internal fun MarmotInterface.stageMediaReply(
    account: String,
    group: String,
    target: String,
    caption: String?,
    attachments: List<PendingAttachment>,
): MediaReplyDraft? {
    val selected = selectedMessageDraft(account, group)
    val draft = selected.draft
    val matchedAttachmentIds = matchingReplyDraftAttachmentIds(account, selected, attachments)
    val emptySlot = draft == null || (draft.content.isBlank() && draft.mediaAttachments.isEmpty())
    // Sending trims the caption; whitespace retained by the composer does not represent a newer message.
    val conflictingContent = !emptySlot && (matchedAttachmentIds == null || draft.content.trim() != caption.orEmpty())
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
    val revision = saveMessageDraftIfRevision(account, selected.revision, caption.orEmpty(), target, staged).revision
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
): MediaReplyDraft? {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        runCatchingCancellable {
            appState.marmotIo { stageMediaReply(account, group.groupIdHex, target, caption, attachments) }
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
@Suppress("LongParameterList") // The reply's target, caption, picks, draft mode, and the caller's two owner checks.
internal suspend fun ConversationController.admitQueuedMediaSource(
    account: String,
    target: String?,
    caption: String?,
    attachments: List<PendingAttachment>,
    canQueue: () -> Boolean,
    beforeQueue: () -> Boolean,
    stageReplyInDraft: Boolean,
): QueuedMediaSource? {
    val reply =
        if (stageReplyInDraft) {
            target?.let { prepareQueuedMediaReply(account, it, caption, attachments) }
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
 * Picker staging order can differ from send order; consuming matches preserves duplicate occurrences.
 */
private fun MarmotInterface.matchingReplyDraftAttachmentIds(
    account: String,
    selected: SelectedMessageDraftFfi,
    attachments: List<PendingAttachment>,
): List<String>? {
    val descriptors = selected.draft?.mediaAttachments ?: return null
    // A reply holds its picks in memory, so a file-backed draft attachment is never one of them; MDK also
    // refuses to read one whole.
    val comparable = descriptors.none { it.fileBacked } && descriptors.size == attachments.size
    return if (comparable && descriptors.map { it.id }.distinct().size == descriptors.size) {
        val remaining = attachments.withIndex().toMutableList()
        val matches = arrayOfNulls<String>(attachments.size)
        descriptors.forEach { descriptor ->
            val bytes = messageDraftAttachmentIfRevision(account, selected.revision, descriptor.id)
            val index = remaining.indexOfFirst { descriptor.matches(it.value, bytes) }
            if (index >= 0) {
                val matched = remaining.removeAt(index)
                matches[matched.index] = descriptor.id
            }
        }
        matches.takeIf { it.all { id -> id != null } }?.filterNotNull()
    } else {
        null
    }
}

/** A same-name replacement or a metadata edit cannot be mistaken for a reordered original pick. */
private fun SelectedMessageDraftAttachmentFfi.matches(
    attachment: PendingAttachment,
    bytes: ByteArray?,
): Boolean {
    val sameMetadata =
        fileName == attachment.fileName && mediaType == attachment.mediaType && dim == attachment.dim
    return sameMetadata && thumbhash == attachment.thumbhash && bytes?.contentEquals(attachment.plaintextBytes) == true
}
