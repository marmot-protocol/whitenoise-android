package dev.ipf.whitenoise.android.media.sandbox

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Permissionless codec worker. The control looper and watchdog never run native decoder work. */
class MediaDecodeService : Service() {
    private val codec = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::accept))

    /** Installs the process filter before returning the only endpoint that can deliver untrusted input. */
    override fun onBind(intent: Intent): IBinder {
        MediaProcessRestriction.install()
        return messenger.binder
    }

    /** Handles one control message: RETIRE ends this process, a DECODE runs on the codec thread under the watchdog. */
    @Suppress("ReturnCount") // Invalid control messages never enter the codec queue.
    private fun accept(message: Message): Boolean {
        if (!Process.isIsolated()) return true
        if (message.what == MediaDecodePolicy.RETIRE) {
            // The debug noncooperation fixture ignores this, the host must still wait for system-confirmed death.
            if (!MediaDecodeDebugFixtures.ignoringRetirement()) Process.killProcess(Process.myPid())
            return true
        }
        if (message.what != MediaDecodePolicy.DECODE) return true
        val reply = message.replyTo ?: return true
        val data = message.data
        val requestId = message.arg1
        // Arm a stubborn fixture on this looper, so a RETIRE queued behind its DECODE is already ignored. The guard
        // keeps release builds from unparcelling the request, descriptors included, on the control looper.
        if (dev.ipf.whitenoise.android.BuildConfig.DEBUG) MediaDecodeDebugFixtures.arm(data.getInt("operation"))
        codec.execute {
            val killer =
                watchdog.schedule(
                    { Process.killProcess(Process.myPid()) },
                    MediaDecodePolicy.WATCHDOG_MS,
                    TimeUnit.MILLISECONDS,
                )
            try {
                if (dev.ipf.whitenoise.android.BuildConfig.DEBUG &&
                    data.getInt("operation") == MediaDecodePolicy.DEBUG_BAD_REPLY
                ) {
                    sendMalformedMediaReply(reply.binder, requestId, data.getInt("edge"))
                    return@execute
                }
                val result =
                    try {
                        execute(data)
                    } catch (_: Exception) {
                        Bundle()
                    } catch (_: OutOfMemoryError) {
                        Bundle()
                    }
                sendMediaDecodeReply(reply.binder, requestId, result)
            } catch (_: Exception) {
                // The host has gone away; never retry or decode in its privileged process.
            } finally {
                killer.cancel(false)
            }
        }
        return true
    }

    @Suppress("DEPRECATION", "ReturnCount") // Legacy framework descriptors and fail-closed operation guards.
    private fun execute(data: Bundle): Bundle {
        val response = MediaDecodeReply.workerIsolationBundle(this, data.getString("canaryPath"), includeUid = true)
        val input = data.getParcelable<ParcelFileDescriptor>("input") ?: return response
        val output = data.getParcelable<SharedMemory>("output") ?: return response.also { input.close() }
        input.use {
            output.use {
                if (data.getInt("version") != MediaDecodePolicy.VERSION) return response
                response.putInt("inputWriteErrno", MediaDecodeReply.readOnlyInputErrno(input))
                return imageOperation(input, output, data, response)
            }
        }
    }

    // Each metadata-only operation returns before pixel allocation.
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun imageOperation(
        input: ParcelFileDescriptor,
        output: SharedMemory,
        data: Bundle,
        response: Bundle,
    ): Bundle {
        val operation = data.getInt("operation")
        if (MediaDecodeDebugFixtures.hang(operation)) return response
        if (operation == MediaDecodePolicy.PDF_INSPECT || operation == MediaDecodePolicy.PDF_RENDER_PAGE) {
            return PdfPageDecoder.execute(input, output, data, response)
        }
        val bytes = readDecoderInput(input) ?: return response
        if (MediaDecodeDebugFixtures.canary(operation)) {
            return MediaDecodeDebugFixtures.retainCanary(bytes, input, operation, response)
        }
        if (operation == MediaDecodePolicy.EXIF) {
            response.putInt(
                "orientation",
                dev.ipf.whitenoise.android.media.MediaPipeline
                    .readExifOrientationInDecoder(bytes),
            )
            response.putBoolean("success", true)
            return response
        }
        if (operation == MediaDecodePolicy.INSPECT || operation == MediaDecodePolicy.VIEWER_SVG_INSPECT) {
            writeInspection(bytes, operation, response)
            return response
        }
        val bitmap =
            when (operation) {
                MediaDecodePolicy.DECODE ->
                    PlatformMediaDecoder.decode(
                        bytes,
                        data.getInt("edge"),
                        data.getBoolean("oriented"),
                    )
                MediaDecodePolicy.SVG -> PlatformMediaDecoder.svg(bytes)
                MediaDecodePolicy.VIEWER_SVG_REGION ->
                    ViewerSvgDecoder.region(
                        bytes,
                        readViewerSvgRegion(data),
                        data.getInt("edge"),
                    )
                MediaDecodePolicy.REGION ->
                    PlatformMediaDecoder.region(
                        bytes,
                        MediaImageRegion(
                            data.getInt("left"),
                            data.getInt("top"),
                            data.getInt("right"),
                            data.getInt("bottom"),
                        ),
                        data.getInt("edge"),
                    )
                else -> null
            } ?: return response
        WorkerBitmapOutput.normalize(bitmap)?.usePixels(output, data.getInt("edge"), response)
        return response
    }

    private fun writeInspection(
        bytes: ByteArray,
        operation: Int,
        response: Bundle,
    ) {
        val inspection =
            if (
                operation == MediaDecodePolicy.VIEWER_SVG_INSPECT
            ) {
                ViewerSvgDecoder.inspect(bytes)
            } else {
                PlatformMediaDecoder.inspect(bytes)
            }
        inspection?.let { info ->
            response.putInt("width", info.width)
            response.putInt("height", info.height)
            response.putString("mime", info.mime)
            response.putInt("orientation", info.orientation)
            response.putBoolean("success", true)
        }
    }

    private fun Bitmap.usePixels(
        output: SharedMemory,
        edge: Int,
        response: Bundle,
    ) {
        try {
            if (!WorkerBitmapOutput.accepts(this)) return
            val count = MediaDecodePolicy.pixelBytes(width, height, edge, output.size) ?: return
            val buffer = output.mapReadWrite()
            try {
                buffer.limit(count)
                copyPixelsToBuffer(buffer)
                response.putInt("width", width)
                response.putInt("height", height)
                response.putBoolean("success", true)
            } finally {
                SharedMemory.unmap(buffer)
            }
        } finally {
            recycle()
        }
    }

    override fun onDestroy() {
        codec.shutdownNow()
        watchdog.shutdownNow()
        super.onDestroy()
        if (Process.isIsolated() && !MediaDecodeDebugFixtures.ignoringRetirement()) Process.killProcess(Process.myPid())
    }
}

/**
 * The only pixel layout a worker copies back to the host: tightly packed, premultiplied sRGB `ARGB_8888`.
 *
 * Android treats `inPreferredConfig = ARGB_8888` as a preference. A 16-bit PNG decodes to `RGBA_F16` and some
 * 10-bit sources to `RGBA_1010102`, so a decoded bitmap is redrawn into the accepted layout before it is copied.
 */
internal object WorkerBitmapOutput {
    fun accepts(bitmap: Bitmap): Boolean =
        bitmap.config == Bitmap.Config.ARGB_8888 &&
            bitmap.rowBytes == bitmap.width * Int.SIZE_BYTES &&
            (!bitmap.hasAlpha() || bitmap.isPremultiplied)

    /**
     * Returns [bitmap] when it is already accepted, otherwise a same-size sRGB `ARGB_8888` copy. The source is
     * recycled when it is replaced, and also when no copy can be made; null means nothing was produced.
     */
    @Suppress("TooGenericExceptionCaught") // A failed draw of untrusted pixels drops the frame, never the worker.
    fun normalize(bitmap: Bitmap): Bitmap? {
        if (accepts(bitmap)) return bitmap
        var copy: Bitmap? = null
        return try {
            copy =
                Bitmap.createBitmap(
                    bitmap.width,
                    bitmap.height,
                    Bitmap.Config.ARGB_8888,
                    bitmap.hasAlpha(),
                    ColorSpace.get(ColorSpace.Named.SRGB),
                )
            Canvas(copy).drawBitmap(bitmap, 0f, 0f, null)
            copy
        } catch (_: OutOfMemoryError) {
            copy?.recycle()
            null
        } catch (_: RuntimeException) {
            copy?.recycle()
            null
        } finally {
            bitmap.recycle()
        }
    }

    /** Bytes per pixel of the codec's own output config, which can be wider than the `ARGB_8888` it was asked for. */
    fun decodedBytesPerPixel(config: Bitmap.Config?): Int =
        when (config) {
            Bitmap.Config.RGBA_F16 -> Long.SIZE_BYTES
            else -> Int.SIZE_BYTES
        }
}

/**
 * Debug-only worker fixtures for device instrumentation. Each entry point is inert unless the build is
 * debuggable, and the state here exists only inside one isolated worker process.
 */
internal object MediaDecodeDebugFixtures {
    // A production build never writes these fields.
    @Volatile private var retainedCanary: String? = null

    @Volatile private var retainedDescriptor: ParcelFileDescriptor? = null

    @Volatile private var ignoreRetirement = false

    private const val CANARY_DIGEST_CHARS = 16

    /** Whether this worker was told to ignore RETIRE and its own teardown, as a compromised worker could. */
    fun ignoringRetirement(): Boolean = dev.ipf.whitenoise.android.BuildConfig.DEBUG && ignoreRetirement

    /** Makes the stubborn hang ignore RETIRE from the moment its DECODE is accepted, before any later message. */
    fun arm(operation: Int) {
        if (dev.ipf.whitenoise.android.BuildConfig.DEBUG && operation == MediaDecodePolicy.DEBUG_STUBBORN_HANG) {
            ignoreRetirement = true
        }
    }

    /** Runs a hang fixture and returns true, the stubborn variant having been armed to ignore RETIRE. */
    fun hang(operation: Int): Boolean {
        val stubborn = operation == MediaDecodePolicy.DEBUG_STUBBORN_HANG
        if (!dev.ipf.whitenoise.android.BuildConfig.DEBUG || (operation != MediaDecodePolicy.DEBUG_HANG && !stubborn)) {
            return false
        }
        Thread.sleep(MediaDecodePolicy.DEBUG_HANG_MS)
        return true
    }

    /** Whether [operation] is a worker-state canary request. */
    fun canary(operation: Int): Boolean =
        dev.ipf.whitenoise.android.BuildConfig.DEBUG &&
            (operation == MediaDecodePolicy.DEBUG_CANARY || operation == MediaDecodePolicy.DEBUG_IGNORE_RETIRE)

    /**
     * Reports the state an earlier input left in this process, then retains this input's digest and a
     * duplicate of its descriptor. A fresh generation reports neither, a reused worker reports both.
     */
    fun retainCanary(
        bytes: ByteArray,
        input: ParcelFileDescriptor,
        operation: Int,
        response: Bundle,
    ): Bundle {
        val previousDescriptor =
            retainedDescriptor?.let { descriptor ->
                runCatching {
                    android.system.Os.lseek(descriptor.fileDescriptor, 0L, android.system.OsConstants.SEEK_SET)
                    readDecoderInput(descriptor)?.let(::digest)
                }.getOrNull() ?: "unreadable"
            }
        val previous = retainedCanary
        retainedCanary = digest(bytes)
        retainedDescriptor = ParcelFileDescriptor.dup(input.fileDescriptor)
        if (operation == MediaDecodePolicy.DEBUG_IGNORE_RETIRE) ignoreRetirement = true
        response.putString("mime", "${Process.myPid()}:${previous ?: "-"}:${previousDescriptor ?: "-"}")
        response.putBoolean("success", true)
        return response
    }

    private fun digest(bytes: ByteArray): String = MediaDecodeReply.sha256Hex(bytes).take(CANARY_DIGEST_CHARS)
}

/** Local codec resource ceilings, independent of the shared attachment transfer policy. */
internal object MediaDecodePolicy {
    const val MAX_INPUT_BYTES = 64 * 1024 * 1024
    const val MAX_EDGE = 4096
    const val MAX_OUTPUT_BYTES = 64 * 1024 * 1024
    const val MAX_SOURCE_EDGE = 32768
    const val MAX_SOURCE_PIXELS = 200_000_000L
    const val DEADLINE_MS = 8000L
    const val WATCHDOG_MS = 6000L
    const val VIEWER_SINGLE_PASS_MAX_DURATION_MS = 60_000L

    /** What a retry keeps of its budget while it waits for the worker ahead: a worker's start, one decode, its exit. */
    const val RETRY_RESERVE_MS = 2000L

    /** What a paired exchange keeps back from waiting on its second reply, so retirement can still be confirmed. */
    const val PAIR_RETIREMENT_RESERVE_MS = 1000L
    const val VERSION = 3
    const val PDF_INSPECT = 17
    const val PDF_RENDER_PAGE = 18
    const val DECODE = 1
    const val INSPECT = 2
    const val SVG = 3
    const val RESPONSE = 4
    const val PROBE = 5
    const val WAVEFORM = 6
    const val DEBUG_HANG = 7
    const val EXIF = 8
    const val RETIRE = 9
    const val REGION = 10
    const val DEBUG_BAD_REPLY = 11
    const val VIEWER_SVG_INSPECT = 15
    const val VIEWER_SVG_REGION = 16
    const val DEBUG_REPLY_KINDS = 4
    const val DEBUG_CANARY = 12
    const val DEBUG_IGNORE_RETIRE = 13
    const val DEBUG_STUBBORN_HANG = 14
    const val MAX_REGION_DECODE_PIXELS = 16_777_216L
    const val WAVEFORM_DEADLINE_MS = 40000L
    const val REFUSAL_TTL_MS = 60000L
    const val MAX_REFUSALS = 64
    const val SVG_EDGE = 1024
    const val MAX_MIME_CHARS = 64
    const val MAX_EXIF_ORIENTATION = 8
    const val DEBUG_HANG_MS = 30000L
    const val MAX_REPLY_BYTES = 4096
    const val STAGING_CHUNK_BYTES = 16 * 1024

    fun outputCapacity(edge: Int): Int? =
        edge.takeIf { it in 1..MAX_EDGE }?.let {
            (it.toLong() * it * Int.SIZE_BYTES).takeIf { size -> size <= MAX_OUTPUT_BYTES }?.toInt()
        }

    fun sourceAllowed(
        width: Int,
        height: Int,
    ): Boolean =
        width in 1..MAX_SOURCE_EDGE &&
            height in 1..MAX_SOURCE_EDGE &&
            width.toLong() * height <= MAX_SOURCE_PIXELS

    /**
     * Sampling for an admitted edge and source-bounded region. A codec whose output is wider than `ARGB_8888`
     * ([bytesPerPixel] above 4, such as a 16-bit PNG's `RGBA_F16`) samples further so its intermediate stays within
     * the same byte budget, which can leave the region below the requested edge; the viewer upscales that tile.
     * Admission of the region and four-byte decodes are unchanged.
     */
    fun regionSampleSize(
        region: MediaImageRegion,
        edge: Int,
        bytesPerPixel: Int = Int.SIZE_BYTES,
    ): Int? {
        var sample = 1
        while (maxOf(region.width, region.height) / (sample * 2) >= edge) sample *= 2
        if (regionDecodePixels(region, sample) > MAX_REGION_DECODE_PIXELS) return null
        while (regionDecodePixels(region, sample) * bytesPerPixel > MAX_REGION_DECODE_PIXELS * Int.SIZE_BYTES) {
            sample *= 2
        }
        return sample
    }

    private fun regionDecodePixels(
        region: MediaImageRegion,
        sample: Int,
    ): Long = ((region.width.toLong() + sample - 1) / sample) * ((region.height.toLong() + sample - 1) / sample)

    fun pixelBytes(
        width: Int,
        height: Int,
        edge: Int,
        capacity: Int,
    ): Int? =
        if (width in 1..edge && height in 1..edge && edge in 1..MAX_EDGE) {
            (width.toLong() * height * Int.SIZE_BYTES)
                .takeIf { it <= capacity && it <= MAX_OUTPUT_BYTES }
                ?.toInt()
        } else {
            null
        }
}

internal data class ImageInspection(
    val width: Int,
    val height: Int,
    val mime: String,
    val orientation: Int,
)

/** Android rejects hyphens; unsigned generations also remain valid after the signed counter wraps. */
internal fun workerInstanceName(
    lane: String,
    generation: Int,
): String = "${lane}_${Integer.toUnsignedString(generation)}"

internal data class MediaProbe(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val poster: Bitmap?,
)

/** Serialized by the process media slot; only actual source failures acquire a short cooldown. */
internal class MediaRefusalCache(
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val refusals = LinkedHashMap<String, Long>()

    /**
     * Checks caller validity before consulting a millisecond cooldown keyed by source identity.
     * Cancellation and interruption propagate without caching. A null result or caught decode failure
     * acquires a bounded cooldown only if still attributable and a second validity check succeeds.
     * The process media-slot owner must serialize access; this cache supplies no lock.
     */
    fun <T> attempt(
        key: String,
        check: () -> Unit,
        attributable: () -> Boolean = { true },
        block: () -> T?,
    ): T? {
        check()
        if ((refusals[key] ?: 0L) > now()) return null
        val result =
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: InterruptedException) {
                throw error
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        if (result == null && attributable()) {
            check() // A retired or timed-out call cannot mark a healthy source as malformed.
            refusals[key] = now() + MediaDecodePolicy.REFUSAL_TTL_MS
            while (refusals.size > MediaDecodePolicy.MAX_REFUSALS) refusals.remove(refusals.keys.first())
        }
        return result
    }
}
