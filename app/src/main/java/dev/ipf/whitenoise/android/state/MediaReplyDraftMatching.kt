package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex

/**
 * Maps each outgoing pick to a distinct native attachment using revision-bound bytes and metadata.
 * Picks carrying an explicit [PendingAttachment.nativeDraftAttachmentId] match only that exact native ID;
 * unbound picks fall back to content matching. Repeated picks of one composer `document-*` attachment are
 * validated while that descriptor's bytes are in scope and receive fresh `document-*` IDs for staging.
 */
@Suppress("ReturnCount") // Distinct fail-closed gates keep unreadable, file-backed, or conflicting drafts intact.
internal fun MarmotInterface.matchReplyDraftAttachments(
    account: String,
    selected: SelectedMessageDraftFfi,
    attachments: List<PendingAttachment>,
): MatchedReplyDraftAttachments? {
    val descriptors = selected.draft?.mediaAttachments ?: return null
    // A reply holds its picks in memory, so a file-backed draft attachment is never one of them; MDK also
    // refuses to read one whole.
    val distinctIds = descriptors.map { it.id }.distinct().size == descriptors.size
    if (descriptors.any { it.fileBacked } || !distinctIds || descriptors.size > attachments.size) return null
    val remaining = attachments.withIndex().toMutableList()
    val matches = arrayOfNulls<String>(attachments.size)
    val rewrittenOriginals = LinkedHashMap<String, MessageDraftAttachmentFfi>()
    for (descriptor in descriptors) {
        val bytes = messageDraftAttachmentIfRevision(account, selected.revision, descriptor.id) ?: return null
        val index = nextMatchingIndex(descriptor, remaining, bytes)
        if (index < 0) return null
        val matched = remaining.removeAt(index)
        matches[matched.index] = descriptor.id
        recordRewrittenOriginal(descriptor, bytes, matched.value, rewrittenOriginals)
        val matchedDocumentById =
            matched.value.nativeDraftAttachmentId == descriptor.id && descriptor.id.isComposerDocumentAttachmentId()
        if (matchedDocumentById && !consumeDuplicateDocumentPicks(descriptor, bytes, remaining, matches)) return null
    }
    if (remaining.isNotEmpty()) return null
    return MatchedReplyDraftAttachments(matches.filterNotNull(), rewrittenOriginals)
}

/** Records the original native row when staging rewrote bytes or normalized a legacy filename. */
private fun recordRewrittenOriginal(
    descriptor: SelectedMessageDraftAttachmentFfi,
    nativeBytes: ByteArray,
    outgoing: PendingAttachment,
    rewrittenOriginals: MutableMap<String, MessageDraftAttachmentFfi>,
) {
    val bytesChanged = !nativeBytes.contentEquals(outgoing.plaintextBytes)
    if (bytesChanged || descriptor.fileName != outgoing.fileName) {
        val restoreBytes = if (bytesChanged) nativeBytes else outgoing.plaintextBytes
        rewrittenOriginals[descriptor.id] = descriptor.toOriginalAttachment(restoreBytes)
    }
}

/** Validates and assigns fresh `document-*` IDs to extra composer occurrences sharing [descriptor]'s native ID. */
private fun consumeDuplicateDocumentPicks(
    descriptor: SelectedMessageDraftAttachmentFfi,
    bytes: ByteArray,
    remaining: MutableList<IndexedValue<PendingAttachment>>,
    matches: Array<String?>,
): Boolean {
    val iterator = remaining.iterator()
    while (iterator.hasNext()) {
        val candidate = iterator.next()
        if (candidate.value.nativeDraftAttachmentId != descriptor.id) continue
        if (!descriptor.matches(candidate.value, bytes)) return false
        matches[candidate.index] = DOCUMENT_ATTACHMENT_ID_PREFIX + java.util.UUID.randomUUID()
        iterator.remove()
    }
    return true
}

/** Reconstructs the pre-staging native attachment row so rollback restores original bytes and metadata intact. */
private fun SelectedMessageDraftAttachmentFfi.toOriginalAttachment(bytes: ByteArray): MessageDraftAttachmentFfi =
    MessageDraftAttachmentFfi(
        id = id,
        fileName = fileName,
        mediaType = mediaType,
        plaintext = bytes,
        dim = dim,
        thumbhash = thumbhash,
        durationSeconds = durationSeconds,
        waveformSamples = waveformSamples,
    )

/** Matches an exact bound native ID first, falling back to content match only for genuinely unbound picks. */
private fun nextMatchingIndex(
    descriptor: SelectedMessageDraftAttachmentFfi,
    remaining: List<IndexedValue<PendingAttachment>>,
    bytes: ByteArray,
): Int {
    val exactId =
        remaining.indexOfFirst {
            it.value.nativeDraftAttachmentId == descriptor.id && descriptor.matches(it.value, bytes)
        }
    return if (exactId >= 0) {
        exactId
    } else {
        remaining.indexOfFirst {
            it.value.nativeDraftAttachmentId == null && descriptor.matches(it.value, bytes)
        }
    }
}

/** A same-name replacement or a metadata edit cannot be mistaken for a reordered original pick. */
private fun SelectedMessageDraftAttachmentFfi.matches(
    attachment: PendingAttachment,
    bytes: ByteArray,
): Boolean {
    val expectedFileName =
        if (attachment.nativeDraftFileName != null && id == attachment.nativeDraftAttachmentId) {
            attachment.nativeDraftFileName
        } else {
            attachment.fileName
        }
    val sameMetadata =
        fileName == expectedFileName && mediaType == attachment.mediaType && dim == attachment.dim
    return sameMetadata && thumbhash == attachment.thumbhash && matchesBody(attachment, bytes)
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
