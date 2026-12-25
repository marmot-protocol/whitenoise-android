package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.sandbox.IsolatedAnimationDrawable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

private const val PREVIEW_EDGE_PX = 160
private const val PREVIEW_MAX_FRAMES = 10
private const val PREVIEW_MIN_FRAME_MS = 80L
private const val PREVIEW_MAX_FRAME_MS = 500L
private const val PREVIEW_CAPTURE_MS = 1_500L
private const val PREVIEW_CACHE_MAX_BYTES = 20L * 1024 * 1024

/** Room for about two screens of finished loops: one is at most 10 frames of 160 by 160 pixels, or 1 MB. */
private const val PREVIEW_LOOP_CACHE_MAX_BYTES = 16L * 1024 * 1024

internal data class GiphyPreviewFrame(
    val image: ImageBitmap,
    val durationMs: Long,
)

/**
 * Validated, decoded pixels that show the GIF moves. A preview that is not a [fullLoop] holds the two frames that
 * proved it, and a longer recording replaces it later.
 *
 * A tile and the preview cache can hold the same preview, so nobody recycles its frames: they are freed once
 * neither refers to them.
 */
internal class GiphyPreview(
    val frames: List<GiphyPreviewFrame>,
    val fullLoop: Boolean = true,
) {
    /** The memory its pixels take. */
    val byteCount: Int get() = frames.sumOf { it.image.asAndroidBitmap().allocationByteCount }
}

/** A cache of recorded previews for the picker, about two screens of them unless [maxBytes] says otherwise. */
internal fun giphyPreviewCache(maxBytes: Long = PREVIEW_LOOP_CACHE_MAX_BYTES): GiphyPixelCache<GiphyPreview> =
    GiphyPixelCache(maxBytes, GiphyPreview::byteCount)

/** Clears shared GIPHY search, previews, message stills and session load approvals on sign-out or account wipe. */
internal fun clearRemoteGiphyPickerCaches() {
    dev.ipf.whitenoise.android.media.GiphySearchCache.shared
        .clear()
    dev.ipf.whitenoise.android.media.RemoteGiphyAutoLoadSession
        .clear()
    GiphyPreviewLoader.clearSharedCache()
    giphyStills.clear()
}

/**
 * Loads tile previews with two downloads and one recording at a time, because the app runs one animation process.
 *
 * Every tile that asked for a preview is first proven with two frames, which makes it sendable. Longer loops are
 * recorded only while no tile is waiting for its proof, and one that is running stops when a new tile needs the
 * recorder (#5949).
 */
internal class GiphyPreviewLoader(
    private val bytes: RemoteGiphyByteCache = RemoteGiphyByteCache(PREVIEW_CACHE_MAX_BYTES),
    private val previews: GiphyPixelCache<GiphyPreview> = giphyPreviewCache(),
    private val record: suspend (ByteArray, Boolean) -> GiphyPreview? = ::recordGiphyPreview,
    private val fetch: suspend (RemoteGiphyMedia.ImageRequest) -> ByteArray? = ::fetchRemoteGiphyBytes,
) {
    private val downloads = Semaphore(2)
    private val recordings = Semaphore(1)
    private val unproven = MutableStateFlow(0)

    companion object {
        /** Shared bounded byte cache reused across picker opens within the same process. */
        val sharedCache = RemoteGiphyByteCache(PREVIEW_CACHE_MAX_BYTES)

        /** Shared bounded cache of recorded previews, reused like [sharedCache]. */
        val sharedPreviews = giphyPreviewCache()

        /** Creates the loader production uses, over the caches every picker shares. */
        fun shared(): GiphyPreviewLoader = GiphyPreviewLoader(sharedCache, sharedPreviews)

        /** Empties the shared caches, typically on account sign-out or session clear. */
        fun clearSharedCache() {
            sharedCache.trimToSize(0L)
            sharedPreviews.clear()
        }

        /** Shrinks the shared caches according to the current system memory [trim] signal. */
        fun trimSharedCache(trim: PresentationMemoryTrim) {
            sharedCache.trimToSize(trim.targetBytes(PREVIEW_CACHE_MAX_BYTES))
            sharedPreviews.trim(trim)
        }
    }

    /** Revisiting a tile reuses its bounded response until LRU eviction, memory trim, or sign-out clear. */
    internal suspend fun encodedBytes(request: RemoteGiphyMedia.ImageRequest): ByteArray? =
        bytes.get(request.url) ?: fetch(request)?.takeIf { it.isNotEmpty() && it.size <= GIPHY_MAX_BODY_BYTES }?.also {
            bytes.put(request.url, it)
        }

    /** The preview of [media] that is still in memory, so a returning tile can show it in its first frame. */
    fun recent(media: RemoteGiphyMedia): GiphyPreview? = media.imageRequest()?.let { previews.get(it.url) }

    /**
     * Passes [show] the two-frame proof of [media] and then its longer loop, or null when the GIF can't be proven to
     * move. A preview still in memory is shown at once, and only its missing part is recorded. When the longer loop
     * can't be recorded, the tile keeps its proof, which can still be sent.
     *
     * Sending still emits the full-size `result.media` URL; grid tiles intentionally decode the smaller
     * preview rendition so browsing does not download megabytes of original GIFs per tile.
     */
    suspend fun load(
        media: RemoteGiphyMedia,
        show: (GiphyPreview?) -> Unit,
    ) {
        val request = media.imageRequest() ?: return show(null)
        val startedIn = previews.generation
        val known = previews.get(request.url)
        known?.let(show)
        if (known?.fullLoop == true) return
        // Held until the loop is recorded, so waiting for a turn never costs a second request.
        val encoded =
            if (known == null) prove(request, startedIn, show) else downloads.withPermit { encodedBytes(request) }
        val loop = encoded?.let { recordLoop(it) } ?: return
        previews.put(request.url, loop, startedIn)
        show(loop)
    }

    /** Downloads and proves one tile, and returns its bytes when a longer loop is worth recording. */
    private suspend fun prove(
        request: RemoteGiphyMedia.ImageRequest,
        startedIn: Int,
        show: (GiphyPreview?) -> Unit,
    ): ByteArray? {
        unproven.update { it + 1 }
        try {
            val encoded = downloads.withPermit { encodedBytes(request) }
            val proof = encoded?.let { recordings.withPermit { record(it, false) } }
            proof?.let { previews.put(request.url, it, startedIn) }
            show(proof)
            return encoded.takeIf { proof != null }
        } finally {
            unproven.update { it - 1 }
        }
    }

    /** Waits until no tile lacks a proof, then records the longer loop, again from the start if it had to stop. */
    private suspend fun recordLoop(encoded: ByteArray): GiphyPreview? {
        while (true) {
            unproven.first { it == 0 }
            recordings.withPermit { recordUnlessNeeded(encoded) }?.let { return it.loop }
        }
    }

    /** Records the longer loop, or stops and returns null as soon as a tile lacks its proof. */
    private suspend fun recordUnlessNeeded(encoded: ByteArray): FinishedRecording? =
        coroutineScope {
            val needed = async { unproven.first { it > 0 } }
            val recording = async { record(encoded, true) }
            select {
                needed.onAwait { null }
                recording.onAwait { FinishedRecording(it) }
            }.also {
                // The recorder is free only once this scope ends, after the decoder has closed.
                needed.cancel()
                recording.cancel()
            }
        }
}

/** A recording that ran to its end, with its [loop] or null when there was none to keep. */
private class FinishedRecording(
    val loop: GiphyPreview?,
)

/** Opens the isolated decoder for [encoded], records a preview from it, and closes it again. */
private suspend fun recordGiphyPreview(
    encoded: ByteArray,
    fullLoop: Boolean,
): GiphyPreview? {
    val drawable =
        decodeOwnedMedia(
            decode = { MediaPipeline.decodeAnimatedDrawable(encoded, PREVIEW_EDGE_PX) },
            discard = { (it as? java.io.Closeable)?.close() },
        )
    return try {
        (drawable as? IsolatedAnimationDrawable)?.let { captureGiphyPreview(it, fullLoop) }
    } finally {
        (drawable as? java.io.Closeable)?.close()
    }
}

private data class CapturedFrame(
    val image: ImageBitmap,
    val receivedAtMs: Long,
)

/**
 * Records worker-delivered frames on the drawing thread. A still or stalled source cannot enable Send: without a frame
 * that looks different from the opening one there is no preview, neither a proof nor a [fullLoop].
 */
internal suspend fun captureGiphyPreview(
    drawable: IsolatedAnimationDrawable,
    fullLoop: Boolean = true,
): GiphyPreview? = if (fullLoop) captureLoop(drawable) else captureProof(drawable)

/** Looks at every delivered frame, so even a brief change counts, and keeps the opening frame and the changed one. */
private suspend fun captureProof(drawable: IsolatedAnimationDrawable): GiphyPreview? {
    drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
    val opening = drawable.captureFrame()
    val watcher = GiphyChangeWatcher(drawable, opening)
    drawable.callback = watcher
    try {
        drawable.start()
        withTimeoutOrNull(PREVIEW_CAPTURE_MS) { watcher.changed.await() }
    } finally {
        drawable.callback = null
        if (watcher.frame == null) opening.recycle()
    }
    return watcher.frame?.let { GiphyPreview(listOf(opening, it).toProofFrames(), fullLoop = false) }
}

/** Samples frames for a loop that looks like the GIF, a few times a second so that it stays small. */
private suspend fun captureLoop(drawable: IsolatedAnimationDrawable): GiphyPreview? {
    val frames = mutableListOf<CapturedFrame>()
    // The drawable holds its callback weakly, so the loop waits on the callback itself to keep it.
    val callback = GiphyPreviewFrameCallback()
    var handedOff = false
    drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
    drawable.callback = callback
    try {
        frames += drawable.captureFrame()
        var frameNumber = drawable.presentedFrame
        drawable.start()
        withTimeoutOrNull(PREVIEW_CAPTURE_MS) {
            while (frames.size < PREVIEW_MAX_FRAMES) {
                callback.updates.receive()
                val earliestSample = frames.last().receivedAtMs + PREVIEW_MIN_FRAME_MS
                delay((earliestSample - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                val latestFrame = drawable.presentedFrame
                if (latestFrame != frameNumber) {
                    frames += drawable.captureFrame()
                    frameNumber = latestFrame
                }
            }
        }
        // A pause longer than the recording would replace a moving proof with a still.
        if (frames.none { it.differs(from = frames.first()) }) return null
        handedOff = true
        return GiphyPreview(frames.toPreviewFrames())
    } finally {
        drawable.callback = null
        callback.updates.close()
        if (!handedOff) frames.forEach { it.recycle() }
    }
}

/** Whether this frame's pixels are not those of [from]. */
private fun CapturedFrame.differs(from: CapturedFrame) = !image.asAndroidBitmap().sameAs(from.image.asAndroidBitmap())

/** Frees a frame that no preview keeps. */
private fun CapturedFrame.recycle() = image.asAndroidBitmap().recycle()

/** Alternates the two frames at the slowest pace, because two frames at the GIF's own speed would flicker. */
private fun List<CapturedFrame>.toProofFrames() = map { GiphyPreviewFrame(it.image, PREVIEW_MAX_FRAME_MS) }

/** Copies a validated frame at the worker's bounded output size. */
private fun IsolatedAnimationDrawable.captureFrame(): CapturedFrame {
    val pixels = Bitmap.createBitmap(intrinsicWidth, intrinsicHeight, Bitmap.Config.ARGB_8888)
    draw(Canvas(pixels))
    return CapturedFrame(pixels.asImageBitmap(), SystemClock.uptimeMillis())
}

/** Replays the sampled timing and gives the last frame the preceding frame's display time. */
private fun List<CapturedFrame>.toPreviewFrames(): List<GiphyPreviewFrame> {
    val intervals =
        zipWithNext { frame, next ->
            (next.receivedAtMs - frame.receivedAtMs).coerceIn(PREVIEW_MIN_FRAME_MS, PREVIEW_MAX_FRAME_MS)
        }
    return mapIndexed { index, frame ->
        GiphyPreviewFrame(frame.image, intervals.getOrElse(index) { intervals.last() })
    }
}

/** Wakes the sampler of a loop after the worker replaces its last frame. */
private class GiphyPreviewFrameCallback : GiphyFrameCallback() {
    /** Frames that arrive before the sampler looks count as one. */
    val updates = Channel<Unit>(Channel.CONFLATED)

    /** Reports the new frame to the sampler. */
    override fun invalidateDrawable(who: Drawable) {
        updates.trySend(Unit)
    }
}

/** Compares each frame with [opening] while it is presented, because the next one replaces its pixels. */
private class GiphyChangeWatcher(
    private val drawable: IsolatedAnimationDrawable,
    private val opening: CapturedFrame,
) : GiphyFrameCallback() {
    /** Completes once [frame] is known. */
    val changed = CompletableDeferred<Unit>()

    /** The first frame that looks different. */
    var frame: CapturedFrame? = null
        private set

    /** Keeps the presented frame when it is the first that looks different. */
    override fun invalidateDrawable(who: Drawable) {
        if (frame != null) return
        val presented = drawable.captureFrame()
        if (presented.differs(from = opening)) {
            frame = presented
            changed.complete(Unit)
        } else {
            presented.recycle()
        }
    }
}

/** Receives invalidations from the isolated frame stream, which schedules its own playback. */
private abstract class GiphyFrameCallback : Drawable.Callback {
    /** The isolated animation session owns the frame clock. */
    override fun scheduleDrawable(
        who: Drawable,
        what: Runnable,
        `when`: Long,
    ) = Unit

    /** The sampler registers no callbacks with a host scheduler. */
    override fun unscheduleDrawable(
        who: Drawable,
        what: Runnable,
    ) = Unit
}
