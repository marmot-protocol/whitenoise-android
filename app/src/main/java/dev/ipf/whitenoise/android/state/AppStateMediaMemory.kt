package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.attachmentCacheAccount
import dev.ipf.whitenoise.android.media.mergeThumbnailUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Reads plaintext only while account reconciliation permits cache reads. */
internal fun WhiteNoiseAppState.cachedMediaPlaintext(cacheKey: String): ByteArray? {
    assertMainThread { "cachedMediaPlaintext" }
    if (AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)) == null) return null
    return mediaPlaintextCache.get(cacheKey)
}

/** Publishes under the generation captured before the producer obtained its bytes. */
internal fun WhiteNoiseAppState.cacheMediaPlaintext(
    cacheKey: String,
    plaintext: ByteArray,
    bodyToken: AttachmentBodyFence.Token? = AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)),
): Boolean {
    assertMainThread { "cacheMediaPlaintext" }
    val token = bodyToken ?: return false
    var retained = false
    AttachmentBodyFence.publish(token) {
        val previous = mediaPlaintextCache.put(cacheKey, plaintext)
        retained = mediaPlaintextCache.get(cacheKey) === plaintext
        if (retained || previous != null) bumpMediaCacheRevision()
    }
    return retained
}

/** Registers encrypted disk publication before a confirmed own-file card can observe an oversized L1 miss. */
internal fun WhiteNoiseAppState.cacheUploadedAttachment(
    cacheKey: String,
    plaintext: ByteArray,
    ciphertextTag: String?,
    bodyToken: AttachmentBodyFence.Token? = AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)),
) {
    if (bodyToken == null || !AttachmentBodyFence.isCurrent(bodyToken)) return
    cacheMediaPlaintext(cacheKey, plaintext, bodyToken)
    // Disk expiry is hash-scoped; an untagged durable entry could outlive its retention window.
    if (ciphertextTag == null) return
    val token = diskMediaCache.capturePublicationToken()
    outgoingAttachmentCachePublications.publish(cacheKey, listOf(token, ciphertextTag)) {
        withContext(Dispatchers.IO) { diskMediaCache.put(cacheKey, plaintext, token, ciphertextTag, bodyToken) }
    }
}

/** Returns a placeholder or legacy thumbnail without asserting that it satisfies a larger image request. */
internal fun WhiteNoiseAppState.cachedMediaThumbnail(cacheKey: String): android.graphics.Bitmap? {
    assertMainThread { "cachedMediaThumbnail" }
    if (AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)) == null) return null
    return mediaThumbnailCache.get(cacheKey)?.bitmap
}

/** Retains decode provenance so a thumbnail cannot silently satisfy a larger presentation request. */
internal fun WhiteNoiseAppState.cachedMediaThumbnailEntry(
    cacheKey: String,
    requestedMaxEdgePx: Int,
): dev.ipf.whitenoise.android.media.MediaThumbnail? {
    assertMainThread { "cachedMediaThumbnailEntry" }
    if (AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)) == null) return null
    return mediaThumbnailCache.get(cacheKey)?.takeIf { it.satisfies(requestedMaxEdgePx) }
}

/** Keeps at most one resolution per attachment, preserving larger decodes and positive video durations. */
internal fun WhiteNoiseAppState.cacheMediaThumbnail(
    cacheKey: String,
    thumbnail: android.graphics.Bitmap,
    maxEdgePx: Int = dev.ipf.whitenoise.android.media.MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
    durationMs: Long = 0L,
    bodyToken: AttachmentBodyFence.Token? = AttachmentBodyFence.capture(attachmentCacheAccount(cacheKey)),
) {
    assertMainThread { "cacheMediaThumbnail" }
    val token = bodyToken ?: return
    AttachmentBodyFence.publish(token) {
        val entry = mediaThumbnailCache.get(cacheKey).mergeThumbnailUpdate(thumbnail, maxEdgePx, durationMs) ?: return@publish
        val previous = mediaThumbnailCache.put(cacheKey, entry)
        if (mediaThumbnailCache.get(cacheKey) === entry || previous != null) {
            mediaThumbnailRevisionState.update { it + 1L }
        }
    }
}

/** Holds an actively displayed kept thumbnail through cache trims, never through explicit invalidation. */
internal fun WhiteNoiseAppState.retainMediaThumbnail(cacheKey: String): AutoCloseable {
    assertMainThread { "retainMediaThumbnail" }
    val token = Any()
    mediaThumbnailHolds.getOrPut(cacheKey) { mutableSetOf() }.add(token)
    return AutoCloseable {
        assertMainThread { "releaseMediaThumbnail" }
        val holds = mediaThumbnailHolds[cacheKey]
        if (holds?.remove(token) == true && holds.isEmpty()) mediaThumbnailHolds.remove(cacheKey)
    }
}

/** Drops both presentation tiers and retires matching queued thumbnail work. */
internal fun WhiteNoiseAppState.removeMediaMemoryCacheEntry(cacheKey: String) {
    assertMainThread { "removeMediaMemoryCacheEntry" }
    displayThumbnails.retirePending(cacheKey)
    mediaPlaintextCache.remove(cacheKey)
    if (mediaThumbnailCache.remove(cacheKey) != null) mediaThumbnailRevisionState.update { it + 1L }
    bumpMediaCacheRevision()
}

/** Every key currently resident in either in-memory tier, for group-scoped eviction. */
internal fun WhiteNoiseAppState.mediaMemoryCacheKeysSnapshot(): Set<String> {
    assertMainThread { "mediaMemoryCacheKeysSnapshot" }
    return (mediaPlaintextCache.keysSnapshot() + mediaThumbnailCache.keysSnapshot()).toSet()
}
