package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The still images of the newest rows on [records], newest first and at most [maxAttachments]. These are the rows an
 * opened conversation shows first. Animated and video media keep their own decoders, so they are not read here.
 */
internal fun initialPresentationThumbnailTargets(
    records: List<TimelineMessageRecordFfi>,
    maxAttachments: Int = INITIAL_PRESENTATION_THUMBNAIL_LIMIT,
): List<InitialThumbnailTarget> =
    records
        .filter { !it.deleted && it.media.isNotEmpty() }
        .sortedWith(NEWEST_TIMELINE_RECORD_FIRST)
        .asSequence()
        .flatMap { record ->
            visibleStillImages(record).map { (index, reference) ->
                InitialThumbnailTarget(record.messageIdHex, index, reference)
            }
        }.take(maxAttachments.coerceAtLeast(0))
        .toList()

/**
 * The still images [record]'s bubble actually shows: its photos and videos in protocol order, cut to the album's
 * visible frames before animated and video media are dropped, so a hidden album photo never takes a visible one's read.
 */
private fun visibleStillImages(record: TimelineMessageRecordFfi) =
    MessageAttachments
        .accepted(record.media)
        .filter { (_, reference) ->
            MediaReferenceSupport.isImageMedia(reference) || MediaReferenceSupport.isVideoMedia(reference)
        }.sortedBy { it.index }
        .take(MAX_VISIBLE_GALLERY_FRAMES)
        .asSequence()
        .filter { (_, reference) ->
            MediaReferenceSupport.isImageMedia(reference) &&
                MediaPipeline.canSeedStaticThumbnailFromMediaType(reference.mediaType)
        }

/**
 * Reads the persisted display thumbnails of [targets] into the memory cache their bubbles read on their first frame,
 * so an opened conversation shows those images at once instead of a tint, then a thumbhash, then the image.
 *
 * This is the bubble's own derivative read, made earlier: the same account and source fences, the same native
 * retention check (an original MDK no longer retains is skipped), and no original read, transfer or download-policy
 * change. Reads run off the main thread side by side and each lands in memory as soon as it is read, so a budget that
 * cancels the warm keeps what already arrived. A miss or failure leaves the bubble's own load in charge, as before.
 */
internal suspend fun ConversationController.warmInitialDisplayThumbnails(targets: List<InitialThumbnailTarget>) =
    coroutineScope {
        targets
            .filter { thumbnailEntryFor(it.messageIdHex, it.attachmentIndex) == null }
            .forEach { target ->
                val request = displayThumbnailRequest(target.messageIdHex, target.attachmentIndex, target.reference)
                if (request != null) {
                    launch(start = CoroutineStart.UNDISPATCHED) { warmDisplayThumbnail(target, request) }
                }
            }
    }

/** One target's read; a failure leaves the other targets' reads running and the bubble's own load in charge. */
private suspend fun ConversationController.warmDisplayThumbnail(
    target: InitialThumbnailTarget,
    request: DisplayThumbnailRequest,
) {
    runCatchingCancellable {
        val nativeState = displayAttachmentNativeState(target.messageIdHex, target.attachmentIndex)
        if (nativeState == null || nativeState.removesDisplayThumbnail()) return
        val thumbnail = appState.readDisplayThumbnail(request, maxEdgePx = 0, nativeState = nativeState) ?: return
        cacheThumbnail(target.messageIdHex, target.attachmentIndex, thumbnail.bitmap, thumbnail.maxEdgePx)
    }
}

/** The first page's newest still images read ahead of the route; enough to fill an opened conversation's screen. */
private const val INITIAL_PRESENTATION_THUMBNAIL_LIMIT = 6
