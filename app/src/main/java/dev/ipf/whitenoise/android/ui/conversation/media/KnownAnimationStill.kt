package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * The still a returning row can show from memory, or null when nobody knows yet whether its file moves (#5953).
 *
 * A decode records that answer. Without it only a type that never moves is trusted, so an animated GIF or WebP can't
 * get stuck as a still. A still of an animated file says so, and playback then starts as after a fresh decode.
 */
internal fun MediaThumbnail.knownStill(mediaType: String): DecodedAttachmentPresentation.Static? =
    when {
        animated != null -> DecodedAttachmentPresentation.Static(bitmap, animationDeferred = animated)
        MediaPipeline.canSeedStaticThumbnailFromMediaType(mediaType) -> DecodedAttachmentPresentation.Static(bitmap)
        else -> null
    }

/** Keeps [decoded] in the shared thumbnail memory together with whether its file is animated. */
internal fun ConversationController.cacheDecodedStill(
    messageIdHex: String,
    attachmentIndex: Int,
    decoded: DecodedAttachmentPresentation.Static,
    maxEdgePx: Int,
    bodyToken: AttachmentBodyFence.Token?,
) {
    val account = boundAccountRef ?: return
    appState.cacheMediaThumbnail(
        mediaCacheKey(account, group.groupIdHex, messageIdHex, attachmentIndex),
        decoded.bitmap,
        maxEdgePx,
        bodyToken,
        animated = decoded.animationDeferred,
    )
}

/**
 * Whether [shown] needs no file, or its file is on this device so that it can start playing. A failed lookup counts as
 * a missing file, so the row loads it and reports a failure the usual way. So does one that [source] could not read,
 * whatever the lookup says.
 */
internal suspend fun ConversationController.holdsFileToPlay(
    shown: DecodedAttachmentPresentation?,
    messageIdHex: String,
    attachmentIndex: Int,
    pendingBytesHeld: Boolean,
    source: InlineAnimationSource,
): Boolean =
    when {
        (shown as? DecodedAttachmentPresentation.Static)?.animationDeferred != true -> true
        source.fileMissing -> false
        pendingBytesHeld -> true
        else ->
            runCatchingCancellable { hasCachedAttachmentAfterHydration(messageIdHex, attachmentIndex) }
                .getOrDefault(false)
    }
