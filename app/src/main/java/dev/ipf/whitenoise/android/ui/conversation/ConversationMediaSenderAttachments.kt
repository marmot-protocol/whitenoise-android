package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.Thumbhash
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Snapshots now owned by queued sends; each is released when its retained upload ends. */
internal fun adoptedStagedSources(
    controller: ConversationController,
    seeded: List<ConversationController.QueuedAttachmentSend>,
): Set<StagedUploadSource> =
    seeded.flatMapTo(mutableSetOf()) { queued ->
        controller.pendingAttachmentsList(queued.tempId).mapNotNull(PendingAttachment::sourceFile)
    }

/**
 * Completes missing image metadata off the UI thread without replacing existing thumbhashes. Each attachment decodes
 * in the outgoing domain of the draft it is sent from.
 */
internal suspend fun addMissingThumbhashes(attachments: List<PendingAttachment>): List<PendingAttachment> =
    if (attachments.isEmpty()) {
        emptyList()
    } else {
        withContext(Dispatchers.Default) {
            attachments.map { attachment ->
                val needsThumbhash =
                    !attachment.isFileBacked &&
                        attachment.mediaType.startsWith("image/", ignoreCase = true) &&
                        attachment.thumbhash == null
                if (!needsThumbhash) {
                    attachment
                } else {
                    val bitmap =
                        MediaPipeline.decodeSampledBitmap(
                            attachment.plaintextBytes,
                            MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
                            // Each document's thumbhash decodes in the worker of the draft it is sent from.
                            domain = attachment.outgoingDomain,
                        )
                    val hash = bitmap?.let { Thumbhash.encodeFromBitmap(it) }
                    bitmap?.recycle()
                    attachment.copy(thumbhash = hash)
                }
            }
        }
    }
