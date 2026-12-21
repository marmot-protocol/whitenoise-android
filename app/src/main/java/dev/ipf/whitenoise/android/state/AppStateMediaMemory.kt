package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.mergeThumbnailUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal fun WhiteNoiseAppState.cachedMediaPlaintext(cacheKey: String): ByteArray? {
    assertMainThread { "cachedMediaPlaintext" }
    return mediaPlaintextCache.get(cacheKey)
}

internal fun WhiteNoiseAppState.cacheMediaPlaintext(
    cacheKey: String,
    plaintext: ByteArray,
): Boolean {
    assertMainThread { "cacheMediaPlaintext" }
    val previous = mediaPlaintextCache.put(cacheKey, plaintext)
    val retained = mediaPlaintextCache.get(cacheKey) === plaintext
    // Rejected oversized entries can still remove a previous value. Only
    // publish when cache membership actually changed; a no-op rejection
    // must not restart every visible attachment's availability probe.
    if (retained || previous != null) bumpMediaCacheRevision()
    return retained
}

/** Registers encrypted disk publication before a confirmed own-file card can observe an oversized L1 miss. */
internal fun WhiteNoiseAppState.cacheUploadedAttachment(
    cacheKey: String,
    plaintext: ByteArray,
    ciphertextTag: String?,
) {
    cacheMediaPlaintext(cacheKey, plaintext)
    // Disk expiry is hash-scoped; an untagged durable entry could outlive its retention window.
    if (ciphertextTag == null) return
    val token = diskMediaCache.capturePublicationToken()
    outgoingAttachmentCachePublications.publish(cacheKey, listOf(token, ciphertextTag)) {
        withContext(Dispatchers.IO) { diskMediaCache.put(cacheKey, plaintext, token, ciphertextTag) }
    }
}

/** Returns a placeholder or legacy thumbnail without asserting that it satisfies a larger image request. */
internal fun WhiteNoiseAppState.cachedMediaThumbnail(cacheKey: String): android.graphics.Bitmap? {
    assertMainThread { "cachedMediaThumbnail" }
    return mediaThumbnailCache.get(cacheKey)?.bitmap
}

/** Retains decode provenance so a thumbnail cannot silently satisfy a larger presentation request. */
internal fun WhiteNoiseAppState.cachedMediaThumbnailEntry(
    cacheKey: String,
    requestedMaxEdgePx: Int,
): dev.ipf.whitenoise.android.media.MediaThumbnail? {
    assertMainThread { "cachedMediaThumbnailEntry" }
    return mediaThumbnailCache.get(cacheKey)?.takeIf { it.satisfies(requestedMaxEdgePx) }
}

/** Keeps at most one resolution per attachment, preserving larger decodes and positive video durations. */
internal fun WhiteNoiseAppState.cacheMediaThumbnail(
    cacheKey: String,
    thumbnail: android.graphics.Bitmap,
    maxEdgePx: Int = dev.ipf.whitenoise.android.media.MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
    durationMs: Long = 0L,
) {
    assertMainThread { "cacheMediaThumbnail" }
    val entry = mediaThumbnailCache.get(cacheKey).mergeThumbnailUpdate(thumbnail, maxEdgePx, durationMs) ?: return
    val previous = mediaThumbnailCache.put(cacheKey, entry)
    if (mediaThumbnailCache.get(cacheKey) === entry || previous != null) {
        mediaThumbnailRevisionState.update { it + 1L }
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

