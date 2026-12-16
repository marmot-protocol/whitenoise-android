package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineRowKind
import dev.ipf.whitenoise.android.core.mayNameNostrEventCardReference
import dev.ipf.whitenoise.android.core.timelineRowKind
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TimelineMessage
import java.lang.ref.WeakReference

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
    UnsupportedEvent,
    PendingMembership,
    PendingAttachment,
    LoadError,
    OlderMessages,
    RetentionBoundary,
    GroupRecovery,
    TopSpacer,
}

/**
 * Resolves bubble types when the lazy list first asks for a row, so an arriving message types only its own row
 * (#4944). Deletions and edits change every row's type, so they make a new instance and a new list lambda.
 */
@Composable
internal fun rememberTimelineContentTypes(controller: ConversationController): ConversationTimelineContentTypes {
    val locallyDeletedIds = controller.deletedMessageIds
    val edits = controller.editsByTarget
    return remember(locallyDeletedIds, edits, controller) {
        ConversationTimelineContentTypes { item ->
            val messageId = item.record.messageIdHex
            val pendingMedia = MessageProjector.isPendingMedia(item.record)
            val pending =
                if (pendingMedia) {
                    controller.pendingAttachmentsList(messageId)
                } else {
                    emptyList()
                }
            conversationTimelineContentType(
                item,
                locallyDeletedIds,
                edits[messageId]?.latestText,
                pending,
                pendingMedia,
            )
        }
    }
}

/**
 * Content types of timeline rows, resolved on first request and kept while the row's [TimelineMessage] instance is
 * unchanged. A pending media row is resolved on every request because its type also reads the uploads it holds.
 * Rows are held weakly, so a row the timeline has dropped is not kept alive here. Read on the main thread, by lazy list
 * measurement and prefetch.
 */
internal class ConversationTimelineContentTypes(
    private val resolve: (TimelineMessage) -> ConversationTimelineContentType,
) {
    private val byPresentationId =
        HashMap<String, Pair<WeakReference<TimelineMessage>, ConversationTimelineContentType>>()

    fun typeOf(item: TimelineMessage): ConversationTimelineContentType {
        if (MessageProjector.isPendingMedia(item.record)) return resolve(item)
        val kept = byPresentationId[item.presentationId]?.takeIf { (resolved, _) -> resolved.get() === item }
        return kept?.second ?: resolveAndKeep(item)
    }

    private fun resolveAndKeep(item: TimelineMessage): ConversationTimelineContentType {
        // Rows that left the timeline are never asked for again; clearing at a bound keeps them from piling up.
        if (byPresentationId.size >= MAX_RESOLVED_ROWS) byPresentationId.clear()
        return resolve(item).also { type -> byPresentationId[item.presentationId] = WeakReference(item) to type }
    }

    private companion object {
        const val MAX_RESOLVED_ROWS = 2048
    }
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
    pendingMedia: Boolean = MessageProjector.isPendingMedia(item.record),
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
        timelineRowKind(
            record,
            streamingDebugEnabled = false,
            inThread = projected?.thread != null,
        ) == TimelineRowKind.UnsupportedEvent -> ConversationTimelineContentType.UnsupportedEvent
        else ->
            attachmentContentType(projected?.media.orEmpty(), pendingAttachments, pendingMedia) ?: when {
                record.sticker != null -> ConversationTimelineContentType.Sticker
                mayNameNostrEventCardReference(displayedText) -> ConversationTimelineContentType.EventCard
                else -> ConversationTimelineContentType.Text
            }
    }
}

/** Counts visual tiles without parsing imeta tags or materializing a second media projection. */
private fun attachmentContentType(
    confirmed: List<MediaAttachmentOutcomeFfi>,
    pendingAttachments: List<PendingAttachment>,
    pendingMedia: Boolean,
): ConversationTimelineContentType? {
    val confirmedType = confirmedAttachmentType(confirmed)
    if (
        confirmedType == ConversationTimelineContentType.MediaSingle ||
        confirmedType == ConversationTimelineContentType.MediaAlbum
    ) {
        return confirmedType
    }
    val pendingVisuals = pendingAttachments.count(::isPendingVisual)
    return when {
        pendingVisuals > 1 -> ConversationTimelineContentType.MediaAlbum
        pendingVisuals == 1 -> ConversationTimelineContentType.MediaSingle
        confirmedType == ConversationTimelineContentType.Voice || pendingAttachments.any(::isPendingVoice) ->
            ConversationTimelineContentType.Voice
        confirmedType != null || pendingAttachments.isNotEmpty() || pendingMedia -> ConversationTimelineContentType.File
        else -> null
    }
}

/** A second visual forms an album; audio and file cards are fallback shapes. */
private fun confirmedAttachmentType(attachments: List<MediaAttachmentOutcomeFfi>): ConversationTimelineContentType? {
    var type: ConversationTimelineContentType? = null
    for (attachment in attachments) {
        if (isVisualAttachment(attachment)) {
            if (type == ConversationTimelineContentType.MediaSingle) return ConversationTimelineContentType.MediaAlbum
            type = ConversationTimelineContentType.MediaSingle
        } else if (type != ConversationTimelineContentType.MediaSingle && isVoiceAttachment(attachment)) {
            type = ConversationTimelineContentType.Voice
        } else if (type == null) {
            type = ConversationTimelineContentType.File
        }
    }
    return type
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
