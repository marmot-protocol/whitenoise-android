package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex

/**
 * Maps each outgoing pick to a distinct native attachment using revision-bound bytes (for inline rows) or stored
 * descriptor metadata (for file-backed rows, without reading large files into memory). Picks carrying an explicit
 * [PendingAttachment.nativeDraftAttachmentId] match only that exact native ID; unbound picks fall back to content
 * matching. Repeated picks of one composer `document-*` attachment are validated while that descriptor is in scope.
 */
@Suppress("ReturnCount") // Distinct fail-closed gates keep unreadable or conflicting drafts intact.
internal fun MarmotInterface.matchReplyDraftAttachments(
    account: String,
    selected: SelectedMessageDraftFfi,
    attachments: List<PendingAttachment>,
): MatchedReplyDraftAttachments? {
    val descriptors = selected.draft?.mediaAttachments ?: return null
    val distinctIds = descriptors.map { it.id }.distinct().size == descriptors.size
    if (!distinctIds || descriptors.size > attachments.size) return null
    val remaining = attachments.withIndex().toMutableList()
    val matches = arrayOfNulls<String>(attachments.size)
    val rewrittenOriginals = LinkedHashMap<String, MessageDraftAttachmentFfi>()
    val retainedDescriptors = LinkedHashMap<String, SelectedMessageDraftAttachmentFfi>()
    val retainedInlineFingerprints = LinkedHashMap<String, StagedAttachmentFingerprint>()
    val hasFileBacked = attachments.any { it.isFileBacked }
    for (descriptor in descriptors) {
        val matched =
            if (descriptor.fileBacked) {
                matchStoredDescriptor(descriptor, remaining, matches, retainedDescriptors)
            } else {
                matchInlineDescriptor(
                    account,
                    selected,
                    descriptor,
                    remaining,
                    matches,
                    hasFileBacked,
                    rewrittenOriginals,
                    retainedDescriptors,
                    retainedInlineFingerprints,
                )
            }
        if (!matched) return null
    }
    val hasUnexpectedLeftover =
        remaining.any { (_, item) ->
            item.sourceFile == null ||
                item.draftFile != null ||
                item.nativeDraftAttachmentId != null ||
                item.nativeDraftFileBody != null
        }
    if (hasUnexpectedLeftover) return null
    return MatchedReplyDraftAttachments(
        ids = matches.toList(),
        rewrittenOriginals = rewrittenOriginals,
        retainedDescriptors = retainedDescriptors,
        retainedInlineFingerprints = retainedInlineFingerprints,
    )
}

/** Matches one inline draft descriptor by revision-bound bytes, recording rewrite or retention state. */
@Suppress("LongParameterList", "ReturnCount") // Carries revision, descriptor, and match accumulators.
private fun MarmotInterface.matchInlineDescriptor(
    account: String,
    selected: SelectedMessageDraftFfi,
    descriptor: SelectedMessageDraftAttachmentFfi,
    remaining: MutableList<IndexedValue<PendingAttachment>>,
    matches: Array<String?>,
    hasFileBacked: Boolean,
    rewrittenOriginals: MutableMap<String, MessageDraftAttachmentFfi>,
    retainedDescriptors: MutableMap<String, SelectedMessageDraftAttachmentFfi>,
    retainedInlineFingerprints: MutableMap<String, StagedAttachmentFingerprint>,
): Boolean {
    val bytes = messageDraftAttachmentIfRevision(account, selected.revision, descriptor.id) ?: return false
    val index = nextMatchingIndex(descriptor, remaining, bytes)
    if (index < 0) return false
    val matched = remaining.removeAt(index)
    matches[matched.index] = descriptor.id
    recordInlineMatch(
        descriptor,
        bytes,
        matched.value,
        hasFileBacked,
        rewrittenOriginals,
        retainedDescriptors,
        retainedInlineFingerprints,
    )
    val matchedDocumentById =
        matched.value.nativeDraftAttachmentId == descriptor.id && descriptor.id.isComposerDocumentAttachmentId()
    return !matchedDocumentById || consumeDuplicateDocumentPicks(descriptor, bytes, remaining, matches)
}

/** Matches one file-backed draft descriptor without reading its bytes into heap memory. */
private fun matchStoredDescriptor(
    descriptor: SelectedMessageDraftAttachmentFfi,
    remaining: MutableList<IndexedValue<PendingAttachment>>,
    matches: Array<String?>,
    retainedDescriptors: MutableMap<String, SelectedMessageDraftAttachmentFfi>,
): Boolean {
    val index = remaining.indexOfFirst { descriptor.matchesStored(it.value) }
    if (index < 0) return false
    val matched = remaining.removeAt(index)
    matches[matched.index] = descriptor.id
    retainedDescriptors[descriptor.id] = descriptor
    if (descriptor.id.isComposerDocumentAttachmentId()) {
        val iterator = remaining.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (descriptor.matchesStored(candidate.value)) {
                matches[candidate.index] = descriptor.id
                iterator.remove()
            }
        }
    }
    return true
}

/** Records whether a matched inline descriptor is retained untouched or rewritten during staging. */
@Suppress("LongParameterList") // Carries descriptor, native bytes, outgoing item, and match accumulators.
private fun recordInlineMatch(
    descriptor: SelectedMessageDraftAttachmentFfi,
    nativeBytes: ByteArray,
    outgoing: PendingAttachment,
    hasFileBacked: Boolean,
    rewrittenOriginals: MutableMap<String, MessageDraftAttachmentFfi>,
    retainedDescriptors: MutableMap<String, SelectedMessageDraftAttachmentFfi>,
    retainedInlineFingerprints: MutableMap<String, StagedAttachmentFingerprint>,
) {
    if (outgoing.isFileBacked) {
        retainedDescriptors[descriptor.id] = descriptor
        retainedInlineFingerprints[descriptor.id] =
            StagedAttachmentFingerprint(
                fileName = descriptor.fileName,
                mediaType = descriptor.mediaType,
                byteCount = nativeBytes.size.toLong(),
                sha256 = sha256(nativeBytes).toHex(),
            )
        return
    }
    recordRewrittenOriginal(descriptor, nativeBytes, outgoing, rewrittenOriginals)
    if (hasFileBacked && descriptor.id !in rewrittenOriginals) {
        retainedDescriptors[descriptor.id] = descriptor
        retainedInlineFingerprints[descriptor.id] =
            StagedAttachmentFingerprint(
                fileName = descriptor.fileName,
                mediaType = descriptor.mediaType,
                byteCount = nativeBytes.size.toLong(),
                sha256 = sha256(nativeBytes).toHex(),
            )
    }
}

/** Whether [attachment] matches this file-backed draft descriptor by stored ID, size, and metadata. */
private fun SelectedMessageDraftAttachmentFfi.matchesStored(attachment: PendingAttachment): Boolean {
    val stored = attachment.draftFile ?: attachment.nativeDraftFileBody ?: return false
    val expectedFileName =
        if (attachment.nativeDraftFileName != null && id == attachment.nativeDraftAttachmentId) {
            attachment.nativeDraftFileName
        } else {
            attachment.fileName
        }
    return isStoredFile(this, stored) &&
        fileName == expectedFileName &&
        mediaType == attachment.mediaType &&
        dim == attachment.dim &&
        thumbhash == attachment.thumbhash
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
