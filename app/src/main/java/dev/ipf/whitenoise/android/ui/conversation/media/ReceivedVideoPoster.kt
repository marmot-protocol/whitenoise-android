package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaProbe
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Only member-pinned, materialized attachments may share a conversation's automatic A/V worker. */
internal fun receivedVideoTrustDomain(
    controller: ConversationController,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    sender: String,
): AutomaticAvDomain? =
    if (!mine && reference.sourceEpoch > 0uL && reference.ciphertextSha256.length == SHA256_HEX_LENGTH) {
        AutomaticAvDomain.received(controller.mediaTrustDomain, sender)
    } else {
        null
    }

/** Decode the already selected cached source at [maxEdgePx] while the caller holds its file-use lease. */
internal fun probeVideoPoster(
    file: File,
    needsPoster: Boolean,
    domain: AutomaticAvDomain?,
    maxEdgePx: Int = MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
): MediaProbe? = IsolatedMediaDecoder.probe(file, maxEdgePx, needsPoster, domain)

/** Seeds the epoch-scoped [ThumbnailDecodeRequest] and [VideoTileState] from any cached thumbnail. */
@Composable
internal fun rememberVideoPosterState(binding: VideoTileBinding): Pair<ThumbnailDecodeRequest, VideoTileState> {
    val cached =
        remember(binding.pillKey, binding.epoch) {
            binding.controller.thumbnailEntryFor(binding.messageIdHex, binding.attachmentIndex)
        }
    val decodeRequest =
        remember(binding.pillKey, binding.epoch) {
            val cachedRatio = cached?.bitmap?.let { it.width.toFloat() / it.height }
            ThumbnailDecodeRequest(cachedRatio ?: aspectRatioFromDim(binding.reference.dim))
        }
    val state =
        remember(binding.pillKey, binding.epoch) {
            VideoTileState(
                initialPoster = cached?.bitmap?.asImageBitmap(),
                initialPosterMaxEdgePx = cached?.maxEdgePx ?: 0,
                initialDurationMs = cached?.durationMs ?: 0L,
            )
        }
    return decodeRequest to state
}

/** Projects pending bytes and materialized files into bucket-sized cached poster bitmaps and durations. */
@Composable
internal fun videoPosterEffects(
    binding: VideoTileBinding,
    state: VideoTileState,
    decodeRequest: ThumbnailDecodeRequest,
    localFile: File?,
    retainedPendingVideoBytes: ByteArray?,
) {
    val requestedMaxEdgePx = decodeRequest.maxEdgePx
    val reconciliationChange by AttachmentBodyFence.reconciliationChanges.collectAsState()
    pendingVideoPosterEffect(
        binding,
        state,
        decodeRequest,
        retainedPendingVideoBytes,
        requestedMaxEdgePx,
        reconciliationChange,
    )
    materializedVideoPosterEffect(binding, state, decodeRequest, localFile, requestedMaxEdgePx, reconciliationChange)
}

/** Decodes a pending upload's poster frame and duration at [requestedMaxEdgePx]. */
@Suppress("LongParameterList")
@Composable
private fun pendingVideoPosterEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    decodeRequest: ThumbnailDecodeRequest,
    retainedPendingVideoBytes: ByteArray?,
    requestedMaxEdgePx: Int,
    reconciliationChange: Long,
) {
    LaunchedEffect(binding.pillKey, retainedPendingVideoBytes, requestedMaxEdgePx, reconciliationChange) {
        val bytes = retainedPendingVideoBytes ?: return@LaunchedEffect
        val needsPoster = state.needsPosterFor(requestedMaxEdgePx)
        if (requestedMaxEdgePx <= 0 || (!needsPoster && state.durationMs > 0L)) return@LaunchedEffect
        val account = binding.controller.conversationAccountRef ?: return@LaunchedEffect
        val bodyToken = AttachmentBodyFence.capture(account) ?: return@LaunchedEffect
        val frame =
            withContext(Dispatchers.IO) {
                val probed = pendingVideoPosterFrame(bytes, needsPoster, requestedMaxEdgePx)
                probed.copy(bitmap = probed.bitmap?.let(DisplayBitmaps::toHardwareForDisplay))
            }
        var published = false
        AttachmentBodyFence.publishMemoryFor(bodyToken, account) {
            if (frame.durationMs > 0L) {
                state.durationMs = frame.durationMs
                if (frame.bitmap == null) state.recordCachedDuration(binding, frame.durationMs, bodyToken)
            }
            frame.bitmap?.let { state.applyDecodedPoster(binding, decodeRequest, it, requestedMaxEdgePx, bodyToken) }
            published = true
        }
        if (!published) frame.bitmap?.recycle()
    }
}

/**
 * Probes a materialized video file for duration and a poster frame at [requestedMaxEdgePx], and saves a new poster
 * with its length to the encrypted display-thumbnail store so the next start need not copy the clip again (#5974).
 */
@Suppress("LongParameterList")
@Composable
private fun materializedVideoPosterEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    decodeRequest: ThumbnailDecodeRequest,
    localFile: File?,
    requestedMaxEdgePx: Int,
    reconciliationChange: Long,
) {
    LaunchedEffect(localFile, requestedMaxEdgePx, reconciliationChange) {
        val file = localFile ?: return@LaunchedEffect
        // Poster may already be seeded from cache after a sourceEpoch upgrade; still read duration without decoding.
        val needsPoster = state.needsPosterFor(requestedMaxEdgePx)
        if (requestedMaxEdgePx <= 0 || (!needsPoster && state.durationMs > 0L)) return@LaunchedEffect
        val account = binding.controller.conversationAccountRef ?: return@LaunchedEffect
        val bodyToken = AttachmentBodyFence.capture(account) ?: return@LaunchedEffect
        val domain = receivedVideoTrustDomain(binding.controller, binding.reference, binding.mine, binding.sender)
        val thumbnailRequest =
            binding.controller.displayThumbnailRequest(binding.messageIdHex, binding.attachmentIndex, binding.reference)
        val (bitmap, durationMs) =
            withContext(Dispatchers.IO) {
                holdCacheFileInUse(file)
                try {
                    val probed = probeVideoPoster(file, needsPoster, domain, requestedMaxEdgePx)
                    probed?.poster?.let(DisplayBitmaps::toHardwareForDisplay) to (probed?.durationMs ?: 0L)
                } finally {
                    releaseCacheFileInUse(file)
                }
            }
        var published = false
        var shownPoster: Bitmap? = null
        AttachmentBodyFence.publishMemoryFor(bodyToken, account) {
            if (durationMs > 0L) {
                state.durationMs = durationMs
                if (bitmap == null) state.recordCachedDuration(binding, durationMs, bodyToken)
            }
            if (bitmap != null &&
                state.applyDecodedPoster(binding, decodeRequest, bitmap, requestedMaxEdgePx, bodyToken)
            ) {
                shownPoster = bitmap
            }
            published = true
        }
        if (!published) {
            bitmap?.recycle()
        }
        shownPoster?.let { persistVideoPoster(binding, thumbnailRequest, it, requestedMaxEdgePx, state.durationMs) }
    }
}

/** True when this tile still needs a poster decode to satisfy [requestedMaxEdgePx]. */
internal fun VideoTileState.needsPosterFor(requestedMaxEdgePx: Int): Boolean =
    posterBitmap == null ||
        posterMaxEdgePx < requestedMaxEdgePx

/** Updates the cached [MediaThumbnail] duration when a warm poster already satisfied the requested bucket. */
private fun VideoTileState.recordCachedDuration(
    binding: VideoTileBinding,
    durationMs: Long,
    bodyToken: AttachmentBodyFence.Token?,
) {
    if (durationMs <= 0L) return
    val cached = binding.controller.thumbnailEntryFor(binding.messageIdHex, binding.attachmentIndex) ?: return
    if (cached.durationMs != durationMs) {
        binding.controller.cacheThumbnail(
            binding.messageIdHex,
            binding.attachmentIndex,
            cached.bitmap,
            cached.maxEdgePx,
            bodyToken,
            durationMs,
        )
    }
}

/** Publishes and caches a decoded poster bitmap when it still improves on the displayed bucket; true when shown. */
@Suppress("LongParameterList")
private fun VideoTileState.applyDecodedPoster(
    binding: VideoTileBinding,
    decodeRequest: ThumbnailDecodeRequest,
    bitmap: Bitmap,
    requestedMaxEdgePx: Int,
    bodyToken: AttachmentBodyFence.Token?,
): Boolean {
    if (!needsPosterFor(requestedMaxEdgePx)) {
        recordCachedDuration(binding, durationMs, bodyToken)
        bitmap.recycle()
        return false
    }
    binding.controller.cacheThumbnail(
        binding.messageIdHex,
        binding.attachmentIndex,
        bitmap,
        requestedMaxEdgePx,
        bodyToken,
        durationMs,
    )
    posterBitmap = bitmap.asImageBitmap()
    posterMaxEdgePx = requestedMaxEdgePx
    decodeRequest.onDecodedSize(bitmap.width, bitmap.height)
    return true
}

/** Wires bucketed poster sizing and bubble aspect constraints onto [MediaVideoBubble]'s surface. */
@Composable
internal fun Modifier.videoBubbleSizing(
    load: VideoTileLoadState,
    aspectRatio: Float?,
    dim: String?,
): Modifier =
    onSizeChanged(load.decodeRequest::onSizeChanged)
        .then(imageBubbleSizing(aspectRatio, sourceShortSideFromDim(dim)))

private const val SHA256_HEX_LENGTH = 64
