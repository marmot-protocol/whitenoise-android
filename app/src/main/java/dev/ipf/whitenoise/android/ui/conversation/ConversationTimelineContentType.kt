package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.mayNameNostrEventCardReference
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TimelineMessage

/** Lazy list reuse buckets, independent of row keys, scroll position, and attachment download state. */
internal enum class ConversationTimelineContentType {
    System,
    Text,
    Placeholder,
    MediaSingle,
    MediaAlbum,
    Voice,
    File,
    EventCard,
    Poll,
    Sticker,
    Agent,
    PendingMembership,
    LoadError,
    OlderMessages,
    RetentionBoundary,
    GroupRecovery,
    TopSpacer,
}

/**
 * Groups lazy slots by their dominant bubble layout. Uses projected attachment metadata and retained optimistic
 * metadata. Event candidates can share a slot while their cards are still resolving.
 */
internal fun conversationTimelineContentType(
    item: TimelineMessage,
    locallyDeletedIds: Set<String>,
    editedText: String?,
    pendingAttachments: List<PendingAttachment>,
): ConversationTimelineContentType {
    val record = item.record
    val projected = item.projected
    val displayedText = editedText ?: record.plaintext
    return when {
        MessageProjector.isGroupSystem(record) -> ConversationTimelineContentType.System
        projected?.deleted == true ||
            MessageProjector.isDeleted(record.messageIdHex, locallyDeletedIds) ||
            projected?.let(::usesPersistedFailurePresentation) == true -> ConversationTimelineContentType.Placeholder
        projected?.agentItem != null -> ConversationTimelineContentType.Agent
        MessageProjector.isPollKind(record.kind) -> ConversationTimelineContentType.Poll
        else ->
            attachmentContentType(item, pendingAttachments) ?: when {
                record.sticker != null -> ConversationTimelineContentType.Sticker
                mayNameNostrEventCardReference(displayedText) -> ConversationTimelineContentType.EventCard
                else -> ConversationTimelineContentType.Text
            }
    }
}

/** Counts visual tiles without parsing imeta tags or materializing a second media projection. */
private fun attachmentContentType(
    item: TimelineMessage,
    pendingAttachments: List<PendingAttachment>,
): ConversationTimelineContentType? {
    val confirmed = item.projected?.media.orEmpty()
    val confirmedVisuals = confirmed.count(::isVisualAttachment)
    val visuals =
        if (confirmedVisuals > 0) {
            confirmedVisuals
        } else {
            pendingAttachments.count(::isPendingVisual)
        }
    return when {
        visuals > 1 -> ConversationTimelineContentType.MediaAlbum
        visuals == 1 -> ConversationTimelineContentType.MediaSingle
        confirmed.any(::isVoiceAttachment) || pendingAttachments.any(::isPendingVoice) ->
            ConversationTimelineContentType.Voice
        confirmed.isNotEmpty() ||
            pendingAttachments.isNotEmpty() ||
            MessageProjector.isPendingMedia(item.record) -> ConversationTimelineContentType.File
        else -> null
    }
}

/** Matches accepted visual references against the same media families the bubble renders. */
private fun isVisualAttachment(outcome: MediaAttachmentOutcomeFfi): Boolean {
    val reference = (outcome as? MediaAttachmentOutcomeFfi.Accepted)?.reference ?: return false
    return MediaReferenceSupport.isImageMedia(reference) || MediaReferenceSupport.isVideoMedia(reference)
}

/** Checks whether the accepted reference uses the bubble's audio presentation. */
private fun isVoiceAttachment(outcome: MediaAttachmentOutcomeFfi): Boolean =
    (outcome as? MediaAttachmentOutcomeFfi.Accepted)?.reference?.let(MediaReferenceSupport::isAudioMedia) == true

/** File-backed audio uploads use the pending file card until published. */
private fun isPendingVoice(attachment: PendingAttachment): Boolean {
    val audio = attachment.mediaType.startsWith("audio/", ignoreCase = true)
    return audio && !attachment.isFileBacked
}

/** Matches the optimistic upload tile families. */
private fun isPendingVisual(attachment: PendingAttachment): Boolean {
    val mime = attachment.mediaType
    return mime.startsWith("image/", ignoreCase = true) || mime.startsWith("video/", ignoreCase = true)
}
