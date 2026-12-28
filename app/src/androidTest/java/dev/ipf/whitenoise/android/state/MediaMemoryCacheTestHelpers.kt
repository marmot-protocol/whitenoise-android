package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.attachmentCacheAccount

/** Synchronous fixture helper capturing the current body token for device tests that seed L1 plaintext directly. */
internal fun WhiteNoiseAppState.cacheMediaPlaintext(
    cacheKey: String,
    plaintext: ByteArray,
): Boolean = cacheMediaPlaintext(cacheKey, plaintext, AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)))

/** Synchronous fixture helper capturing the current body token for device tests that seed uploaded attachments. */
internal fun WhiteNoiseAppState.cacheUploadedAttachment(
    cacheKey: String,
    plaintext: ByteArray,
    ciphertextTag: String?,
) = cacheUploadedAttachment(
    cacheKey,
    plaintext,
    ciphertextTag,
    AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)),
)

/** Synchronous fixture helper capturing the current body token for device tests that seed L1 thumbnails directly. */
internal fun WhiteNoiseAppState.cacheMediaThumbnail(
    cacheKey: String,
    thumbnail: Bitmap,
    maxEdgePx: Int = MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
    durationMs: Long = 0L,
) = cacheMediaThumbnail(
    cacheKey,
    thumbnail,
    maxEdgePx,
    AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)),
    durationMs,
)

/** Synchronous fixture helper capturing the current body token for device tests that seed controller thumbnails. */
internal fun ConversationController.cacheThumbnail(
    messageIdHex: String,
    attachmentIndex: Int,
    bitmap: Bitmap,
    maxEdgePx: Int = MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
    durationMs: Long = 0L,
) = cacheThumbnail(
    messageIdHex,
    attachmentIndex,
    bitmap,
    maxEdgePx,
    conversationAccountRef?.let(AttachmentBodyFence::capture),
    durationMs,
)
