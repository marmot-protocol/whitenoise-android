package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.asContextElement
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * One still-image request's source as the transport admits it: its length and content digest, which key the
 * session's refusal ledger, and the input it lends only once the request holds its worker.
 */
internal interface MediaRequestSource {
    /** The source's length in bytes. */
    val size: Long

    /** SHA-256 of the source's content, so a quarantine follows the content rather than where it is held. */
    fun digest(): ByteArray

    /** Lends the source to [block] as a read-only descriptor from [sources], or returns null when it cannot. */
    fun <T> withInput(
        sources: MediaSourceAccess,
        block: (ParcelFileDescriptor) -> T?,
    ): T?
}

/** Caller-owned bytes, staged into a private descriptor for the exchange. */
internal class MediaBytesSource(
    private val bytes: ByteArray,
) : MediaRequestSource {
    override val size: Long get() = bytes.size.toLong()

    /** Digests the bytes in memory, as they are already there. */
    override fun digest(): ByteArray = MessageDigest.getInstance(DIGEST).digest(bytes)

    /** Stages the bytes, unlinked, and lends the staged copy. */
    override fun <T> withInput(
        sources: MediaSourceAccess,
        block: (ParcelFileDescriptor) -> T?,
    ): T? = sources.withInput(bytes, block)
}

/**
 * A private file the app already holds, digested before admission and lent read-only, without a staged copy, only
 * once the request holds its worker. A file whose length changed since it was digested is not lent.
 */
internal class MediaFileSource private constructor(
    private val file: File,
    override val size: Long,
    private val contentDigest: ByteArray,
) : MediaRequestSource {
    /** The digest taken when the source was read. */
    override fun digest(): ByteArray = contentDigest.copyOf()

    /** Opens the file read-only now, so a request still waiting for a worker never holds it. */
    override fun <T> withInput(
        sources: MediaSourceAccess,
        block: (ParcelFileDescriptor) -> T?,
    ): T? = sources.withMediaFileInput(file) { input -> input.takeIf { it.statSize == size }?.let(block) }

    companion object {
        /** Test fault hook, null in production: runs just before [of] reads a file, so a test can hold that read. */
        @Volatile internal var beforeDigestForTest: (() -> Unit)? = null

        /**
         * Reads [file] once in bounded chunks to digest it, never holding more than one chunk. Null when the file is
         * missing, empty, over the decoder's input limit, or changes length while it is read.
         */
        fun of(file: File): MediaFileSource? {
            val size = file.length()
            if (!file.isFile || size !in 1..MediaDecodePolicy.MAX_INPUT_BYTES.toLong()) return null
            val digest = MessageDigest.getInstance(DIGEST)
            val chunk = ByteArray(MediaDecodePolicy.STAGING_CHUNK_BYTES)
            beforeDigestForTest?.invoke()
            val whole =
                file.inputStream().use { stream ->
                    var read = 0L
                    var count = stream.read(chunk)
                    while (count > 0 && read + count <= size) {
                        digest.update(chunk, 0, count)
                        read += count
                        count = stream.read(chunk)
                    }
                    read == size && count < 0
                }
            return MediaFileSource(file, size, digest.digest()).takeIf { whole }
        }
    }
}

private const val DIGEST = "SHA-256"

/** Measurement-only view of still-image lane admission, production installation leaves it unset. */
internal fun interface MediaAdmissionObserver {
    /** Reports how long one request waited for the lane and whether it was admitted before the deadline. */
    fun admission(
        waitNanos: Long,
        admitted: Boolean,
    )
}

/** Supplies parent-owned pixels for one raw frame. */
internal fun interface RawVideoBitmaps {
    fun obtain(
        width: Int,
        height: Int,
    ): Bitmap

    companion object {
        val Fresh = RawVideoBitmaps { width, height -> Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
    }
}

/**
 * Copies one validated packed RGBA frame from worker output memory into parent-owned pixels.
 * [current] is checked after the copy so a retired session never publishes a frame.
 */
internal fun copyRawVideoFrame(
    memory: SharedMemory,
    output: AvStreamOutput,
    bitmaps: RawVideoBitmaps,
    current: () -> Boolean,
): AvStreamFrame.Video {
    val source = memory.mapReadOnly()
    try {
        source.limit(output.byteCount)
        val bitmap = bitmaps.obtain(output.width, output.height)
        var retained = false
        try {
            check(bitmap.byteCount == output.byteCount)
            bitmap.copyPixelsFromBuffer(source)
            if (!current()) throw IOException("Media session retired during output copy")
            return AvStreamFrame.Video(bitmap, output.timestampUs).also { retained = true }
        } finally {
            if (!retained) bitmap.recycle()
        }
    } finally {
        SharedMemory.unmap(source)
    }
}

/**
 * Carries a request's [MediaTrustDomain] from a domain-aware entry point, across the unchanged
 * [IsolatedMediaDecoder] facade, to the transport on the same thread. The transport reads it once, at entry,
 * before any thread hop. A call made outside [within] or [element] is [MediaTrustDomain.Unique].
 */
internal object MediaTrustScope {
    private val active = ThreadLocal<MediaTrustDomain?>()

    /** The domain of the still-image request now being made on this thread. */
    fun current(): MediaTrustDomain = active.get() ?: MediaTrustDomain.Unique

    /** The domain an enclosing [within] or [element] declared on this thread, or null when none did. */
    fun declared(): MediaTrustDomain? = active.get()

    /**
     * A coroutine context element declaring [domain] on whatever thread runs the coroutine, for suspending
     * paths whose decode happens after a thread hop. Work launched into another scope does not inherit it.
     */
    fun element(domain: MediaTrustDomain): kotlin.coroutines.CoroutineContext.Element = active.asContextElement(domain)

    /** Runs [block] with [domain] as this thread's request domain, then restores the previous one. */
    fun <T> within(
        domain: MediaTrustDomain,
        block: () -> T,
    ): T {
        val previous = active.get()
        active.set(domain)
        try {
            return block()
        } finally {
            if (previous == null) active.remove() else active.set(previous)
        }
    }
}

/** Optional synchronous scalar recorder; implementations must be bounded, nonblocking and never throw.
 * Null is the production default: no record allocation, diagnostic clock reads or observer calls.
 * A successful submission is canvas-post completion, never physical display presentation.
 */
@Suppress("LongParameterList") // Primitive records avoid allocating frame objects inside output ownership fences.
internal interface RawAvPlaybackObservation {
    /** Reports one fenced sink attempt; -1 PTS denotes an untimed preparation poster. */
    fun submission(
        activation: Long,
        seek: Long,
        ptsUs: Long,
        mediaBeforeUs: Long,
        mediaAfterUs: Long,
        startNs: Long,
        endNs: Long,
        submitted: Boolean,
    )

    /** Reports successful canvas acquisition/draw/post phases, excluding the outer surface-monitor wait. */
    fun canvas(
        acquireStartNs: Long,
        acquiredNs: Long,
        drawEndNs: Long,
        postEndNs: Long,
    ) = Unit

    /** Reports an authenticated READY UID/PID and activation; retirement still requires the external lifetime trace. */
    fun worker(
        activation: Long,
        uid: Int,
        pid: Int,
        timeNs: Long,
    ) = Unit

    /** Samples the actual device head/underruns; lifetime is a sink identity, not a global track counter. */
    fun audio(
        activation: Long,
        seek: Long,
        lifetime: Int,
        timeNs: Long,
        hardwareFrames: Long,
        underruns: Int,
    ) = Unit
}

/**
 * Longest output edge for playback frames. A frame never shows more pixels than the display's longest side, so a 4K
 * source converts, crosses shared memory and uploads at screen size instead of at the 4096-pixel protocol maximum.
 */
internal fun playbackEdge(context: Context): Int {
    val metrics = context.resources.displayMetrics
    return playbackEdge(maxOf(metrics.widthPixels, metrics.heightPixels))
}

/** Clamps a display's longest side to the protocol range, keeping a usable floor for odd or missing metrics. */
internal fun playbackEdge(longestPx: Int): Int = longestPx.coerceIn(MIN_PLAYBACK_EDGE, AvStreamProtocol.MAX_EDGE)

private const val MIN_PLAYBACK_EDGE = 1280
