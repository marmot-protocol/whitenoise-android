package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.util.Log
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.DisplayThumbnailToken
import dev.ipf.whitenoise.android.media.MediaThumbnail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

private val displayThumbnailTracer = MarmotBridgeTracer()
private const val DISPLAY_THUMBNAIL_STATS_TAG = "DisplayThumbnailStats"

/** Fixed diagnostic categories carry no account, attachment, media or native locator data. */
internal enum class DisplayThumbnailEvent {
    HIT,
    MISS,
    WRITE_ATTEMPT,
    ORIGINAL_MATERIALIZE,
    ORIGINAL_CHUNK,
}

/**
 * Emits only when the device operator opts in with log.tag.DisplayThumbnailStats=DEBUG. It uses Log.println because
 * release builds strip Log.d, and release-like builds are where these counters are qualified.
 */
internal fun recordDisplayThumbnailEvent(event: DisplayThumbnailEvent) {
    if (Log.isLoggable(DISPLAY_THUMBNAIL_STATS_TAG, Log.DEBUG)) {
        Log.println(Log.DEBUG, DISPLAY_THUMBNAIL_STATS_TAG, event.name)
    }
}

/** A producer's immutable account/session and cache-generation fences, captured before any original read. */
internal data class DisplayThumbnailRequest(
    val source: DisplayThumbnailSource,
    val account: String,
    val sessionEpoch: Long,
    val generation: DisplayThumbnailToken,
)

/** Captures the displayed row's authoritative source revision without consulting protocol storage. */
internal fun ConversationController.displayThumbnailRequest(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): DisplayThumbnailRequest? {
    val account = boundAccountRef?.takeIf { it == appState.activeAccountRef } ?: return null
    val source =
        DisplayThumbnailSource(
            mediaCacheKey(account, group.groupIdHex, messageIdHex, attachmentIndex),
            reference.sourceEpoch,
            reference.ciphertextSha256,
            nativeAttachmentSourceId(messageIdHex),
        )
    return DisplayThumbnailRequest(
        source,
        account,
        appState.mediaUploadSessionEpoch(),
        appState.displayThumbnails.captureGeneration(source),
    )
}

/** Main-thread publication check rejects account switches and invalidation during disk or original decoding. */
internal fun WhiteNoiseAppState.displayThumbnailRequestCurrent(request: DisplayThumbnailRequest): Boolean =
    displayThumbnailSessionCurrent(request) && displayThumbnails.isCurrent(request.generation)

/** Account and session ownership remain independent of a source-specific cache eviction. */
internal fun WhiteNoiseAppState.displayThumbnailSessionCurrent(request: DisplayThumbnailRequest): Boolean =
    activeAccountRef == request.account && mediaUploadSessionEpoch() == request.sessionEpoch

/**
 * Reads an expendable derivative off main, only while [nativeState] or Android's own original still backs it.
 * Failures never request a transfer or alter download policy.
 */
internal suspend fun WhiteNoiseAppState.readDisplayThumbnail(
    request: DisplayThumbnailRequest,
    maxEdgePx: Int,
    nativeState: AttachmentTransferStateFfi,
): MediaThumbnail? {
    val entry =
        displayThumbnailTracer.trace("WhiteNoise.displayThumbnail.read") {
            withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val key = request.source.attachmentKey
                    displayThumbnails
                        .takeIf { nativeState.keepsDisplayThumbnail { hostHoldsOriginal(key) } }
                        ?.read(request.source, maxEdgePx, request.generation)
                }.getOrNull()
            }
        }
    val current = entry?.takeIf { displayThumbnailRequestCurrent(request) }
    if (entry != null && current == null) entry.bitmap.recycle()
    recordDisplayThumbnailReadOutcome(hit = current != null)
    return current
}

/** Counts and traces one L2 display-thumbnail read, including first-frame and chat-list warms. */
internal suspend fun recordDisplayThumbnailReadOutcome(hit: Boolean) {
    recordDisplayThumbnailEvent(if (hit) DisplayThumbnailEvent.HIT else DisplayThumbnailEvent.MISS)
    displayThumbnailTracer.trace(
        if (hit) "WhiteNoise.displayThumbnail.hit" else "WhiteNoise.displayThumbnail.miss",
    ) {}
}

/**
 * Waits for the single encoder within the presentation's lifetime, retaining only a weak bitmap while queued.
 * An L1 revisit retries deferred persistence; cancellation or source removal prevents late publication.
 */
internal suspend fun WhiteNoiseAppState.persistDisplayThumbnail(
    request: DisplayThumbnailRequest,
    pixels: WeakReference<Bitmap>,
    maxEdgePx: Int,
) {
    val owner = currentCoroutineContext().job
    // A stored size skips the native check, which runs before the one write permit so no encode waits behind
    // another source's MDK lookup.
    val target =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                if (displayThumbnails.hasMatching(request.source, maxEdgePx, request.generation)) {
                    return@runCatchingCancellable null
                }
                val transfer = request.source.transferRequest() ?: return@runCatchingCancellable null
                val target = resolveNativeAttachmentTarget(transfer) ?: return@runCatchingCancellable null
                val phase = nativeAttachmentState(transfer.copy(sourceMessageIdHex = target.sourceMessageIdHex))
                val backed = phase?.keepsDisplayThumbnail { hostHoldsOriginal(request.source.attachmentKey) } == true
                target.takeIf { backed }
            }.getOrNull()
        } ?: return
    displayThumbnailWritePermit.withPermit {
        if (!displayThumbnailRequestCurrent(request)) return@withPermit
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                if (displayThumbnails.hasMatching(request.source, maxEdgePx, request.generation)) {
                    return@runCatchingCancellable
                }
                val bitmap = pixels.get()?.takeUnless { it.isRecycled } ?: return@runCatchingCancellable
                recordDisplayThumbnailEvent(DisplayThumbnailEvent.WRITE_ATTEMPT)
                displayThumbnailTracer.trace("WhiteNoise.displayThumbnail.write") {
                    displayThumbnails.write(
                        request.source,
                        MediaThumbnail(bitmap, maxEdgePx),
                        request.generation,
                        sourceMessageIdHex = target.sourceMessageIdHex,
                    ) {
                        owner.isActive
                    }
                }
            }
        }
    }
}

/** All original-removal callers also retire every derivative size, including in-flight producers. Run off main. */
internal fun WhiteNoiseAppState.removeMediaDiskCacheEntry(key: String) {
    try {
        diskMediaCache.remove(key)
    } finally {
        displayThumbnails.remove(key)
    }
}

/** Expiry and group cleanup reach unloaded derivatives through the same persisted native ciphertext tags. */
internal fun WhiteNoiseAppState.removeMediaDiskCacheTags(tags: Set<String>) {
    try {
        diskMediaCache.removeByCiphertextTags(tags)
    } finally {
        displayThumbnails.removeByCiphertextTags(tags)
    }
}

/** Removes originals before the final derivative fence, including when original cleanup throws. */
internal fun WhiteNoiseAppState.clearMediaDiskCaches(onFailure: (Throwable) -> Unit = {}) {
    try {
        diskMediaCache.clear(onFailure)
    } finally {
        displayThumbnails.clear(onFailure)
    }
}

/** Reads MDK's current retention phase without materializing an original or using a conversation-memoized answer. */
internal suspend fun ConversationController.displayAttachmentNativeState(
    messageIdHex: String,
    attachmentIndex: Int,
): dev.ipf.marmotkit.AttachmentTransferStateFfi? {
    val request = attachmentTransferRequest(messageIdHex, attachmentIndex) ?: return null
    val target =
        appState.resolveNativeAttachmentTarget(
            request.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)),
        )
    return target?.let { appState.nativeAttachmentState(request.copy(sourceMessageIdHex = it.sourceMessageIdHex)) }
}

/** Confirms native original availability using metadata only, including while a thumbnail is already displayed. */
internal suspend fun ConversationController.hasDisplayAttachmentOriginal(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean {
    if (hasCachedAttachment(messageIdHex, attachmentIndex)) return true
    val request = attachmentTransferRequest(messageIdHex, attachmentIndex)
    return request?.let {
        runCatchingCancellable {
            appState.hasNativeAttachment(it.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)))
        }.getOrDefault(false)
    } ?: false
}
