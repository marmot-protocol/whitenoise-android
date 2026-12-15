package dev.ipf.whitenoise.android.media.sandbox

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import com.google.common.util.concurrent.SettableFuture
import dev.ipf.whitenoise.android.audio.WaveformAccumulator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One selected input or same-domain pair; codec work cannot occupy control or watchdog threads. */
class MediaAvDecodeService : Service() {
    private val codec = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::accept))
    private var admitted = false
    private var identityRequest = 0
    private var identityReply: android.os.IBinder? = null

    /** Exposes only the isolated worker command endpoint; binding admits no source descriptor. */
    override fun onBind(intent: Intent) = messenger.binder

    /** Requires prior exact input-free identity before dispatching bounded selected-source work. */
    @Suppress("ReturnCount") // Refuse unrelated or repeated capabilities before dispatch.
    private fun accept(message: Message): Boolean {
        if (!Process.isIsolated()) return true
        if (message.what == MediaDecodePolicy.RETIRE) {
            Process.killProcess(Process.myPid())
            return true
        }
        if (message.what == AutomaticAvIdentity.MESSAGE) return acceptIdentity(message)
        if (message.what != MediaDecodePolicy.DECODE || admitted) return true
        val reply = message.replyTo?.binder ?: return true
        if (identityRequest != message.arg1 || identityReply != reply) return true
        admitted = true
        val data = Bundle(message.data)
        val requestId = message.arg1
        val second = data.getBundle(AutomaticAvPairProtocol.SECOND_INPUT)
        val limit =
            if (data.getInt("operation") == MediaDecodePolicy.WAVEFORM) {
                WAVEFORM_WORK_MS
            } else {
                MediaDecodePolicy.WATCHDOG_MS
            }
        val firstWatchdog = watchdog.armWatchdog(limit)
        codec.execute {
            runCatching {
                if (second != null) {
                    sendMediaDecodeReply(
                        reply,
                        requestId,
                        decode(data),
                        synchronous = true,
                        transaction = AutomaticAvPairProtocol.FIRST_RESULT,
                    )
                    // The second source has its own deadline. A completed first
                    // reply stays staged on the host if this source times out.
                    watchdog.armWatchdog(limit)
                    firstWatchdog.cancel(false)
                }
                sendMediaDecodeReply(reply, requestId, decode(second ?: data), synchronous = true)
            }
        }
        return true
    }

    /** Encode codec failures without letting one source's refusal become another source's result. */
    private fun decode(data: Bundle): Bundle {
        val response = MediaDecodeReply.workerIsolationBundle(this, data.getString("canaryPath"))
        return try {
            execute(data, response)
        } catch (_: java.io.IOException) {
            response
        } catch (_: Exception) {
            Bundle()
        } catch (_: LinkageError) {
            Bundle()
        } catch (_: OutOfMemoryError) {
            Bundle()
        }
    }

    /** No descriptor or output capability is admitted before the calibrated synchronous callback. */
    @Suppress("ReturnCount") // Each input-free identity refusal precedes descriptor/native admission.
    private fun acceptIdentity(message: Message): Boolean {
        if (admitted || identityRequest != 0 || message.arg1 <= 0) return true
        val reply = message.replyTo?.binder ?: return true
        identityRequest = message.arg1
        identityReply = reply
        if (!runCatching { sendAutomaticAvIdentity(reply, message.arg1) }.getOrDefault(false)) {
            Process.killProcess(Process.myPid())
        }
        return true
    }

    /** Owns and closes the selected FD and shared output mapping, rejecting ranges before JNI entry. */
    @Suppress("DEPRECATION", "ReturnCount") // Refuse each invalid capability before native entry.
    private fun execute(data: Bundle, result: Bundle): Bundle {
        val input = data.getParcelable<ParcelFileDescriptor>("input") ?: return result
        input.use {
            val output = data.getParcelable<SharedMemory>("output") ?: return result
            output.use {
                if (data.getInt("version") != MediaDecodePolicy.VERSION) return result
                val playbackColors = playbackColorsFor(data) ?: return result
                if (data.getLong("positionUs") !in
                    0..TimeUnit.MILLISECONDS.toMicros(MAX_MEDIA_DURATION_MS)
                ) {
                    return result
                }
                val edge = data.getInt("edge")
                if (MediaDecodePolicy.outputCapacity(edge) == null) return result
                val length = data.getLong("length")
                val offset = data.getLong("offset")
                if (!validSelectedMediaRange(input, offset, length)) {
                    return result
                }
                val mode = Os.fcntlInt(input.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
                if (mode != OsConstants.O_RDONLY) return result
                result.putInt("inputWriteErrno", MediaDecodeReply.readOnlyInputErrno(input))
                NativeMediaEngine.ensureLoaded()
                val handle = NativeMediaEngine.nativeOpen(input.fd, offset, length, edge, playbackColors)
                if (handle <= 0L) return result
                try {
                    if (fillResult(handle, data, output, result)) result.putBoolean("success", true)
                } finally {
                    NativeMediaEngine.nativeClose(handle)
                }
            }
        }
        return result
    }

    /** Publishes validated dimensions, duration and optional bounded raw output for the requested operation. */
    @Suppress("ReturnCount") // Distinct absent-audio, empty-waveform and poster refusal boundaries.
    private fun fillResult(
        handle: Long,
        data: Bundle,
        output: SharedMemory,
        result: Bundle,
    ): Boolean {
        val info = NativeMediaOutputPolicy.info(NativeMediaEngine.nativeInfo(handle))
        val swapped = info.rotationDegrees == 90 || info.rotationDegrees == 270
        result.putInt("sourceWidth", if (swapped) info.height else info.width)
        result.putInt("sourceHeight", if (swapped) info.width else info.height)
        result.putLong("duration", TimeUnit.MICROSECONDS.toMillis(info.durationUs))
        if (data.getInt("operation") == MediaDecodePolicy.WAVEFORM) {
            if (info.channels == 0) return false
            val values = waveform(handle) ?: return false
            result.putFloatArray("waveform", values)
        } else if (data.getBoolean("oriented") && info.width > 0) {
            return poster(handle, info.rotationDegrees, data, output, result)
        }
        return true
    }

    /** Accumulates bounded PCM into finite waveform bins under a fixed read count and work deadline. */
    private fun waveform(handle: Long): FloatArray? {
        val samples = ByteBuffer.allocateDirect(NativeMediaOutputPolicy.PCM_CAPACITY)
        val signal = WaveformAccumulator()
        val deadline = android.os.SystemClock.elapsedRealtime() + WAVEFORM_WORK_MS
        repeat(MAX_READS) {
            check(android.os.SystemClock.elapsedRealtime() < deadline)
            samples.clear()
            val frame =
                NativeMediaOutputPolicy.frame(
                    checkedNativeRead(NativeMediaEngine.nativeRead(handle, null, samples)),
                    1,
                )
            when (frame.kind) {
                0 -> return signal.finish()
                2 -> {
                    samples.position(0)
                    samples.limit(frame.bytes)
                    signal.addPcm16(samples, frame.bytes, frame.channels)
                }
                else -> error("Unrequested video output")
            }
        }
        return null
    }

    /** Maps only the selected bounded shared output and closes its mapping after raw poster publication. */
    private fun poster(
        handle: Long,
        rotation: Int,
        data: Bundle,
        output: SharedMemory,
        result: Bundle,
    ): Boolean {
        val edge = data.getInt("edge")
        val targetUs = data.getLong("positionUs")
        val capacity = checkNotNull(MediaDecodePolicy.outputCapacity(edge))
        if (output.size < capacity) return false
        if (targetUs > 0) NativeMediaEngine.nativeSeek(handle, targetUs)
        val pixels = output.mapReadWrite()
        return try {
            val source = if (rotation == 0) pixels else ByteBuffer.allocateDirect(capacity)
            val frame = readPosterFrame(handle, source, edge, targetUs)
            if (frame == null) {
                false
            } else {
                val swapped = rotation == 90 || rotation == 270
                val width = if (swapped) frame.height else frame.width
                val height = if (swapped) frame.width else frame.height
                if (rotation != 0) NativeMediaPixels.rotate(source, pixels, frame.width, frame.height, rotation)
                result.putInt("width", width)
                result.putInt("height", height)
                result.putBoolean("pixels", true)
                true
            }
        } finally {
            SharedMemory.unmap(pixels)
        }
    }

    /** Preserves the covering frame's pixels when the next frame is past the requested position. */
    @Suppress("ReturnCount") // EOF, the target frame and the bounded iteration limit are distinct outcomes.
    private fun readPosterFrame(
        handle: Long,
        source: ByteBuffer,
        edge: Int,
        targetUs: Long,
    ): NativeMediaFrame? {
        var previous: NativeMediaFrame? = null
        repeat(MAX_READS) {
            source.clear()
            val videoEndAfterUs = if (previous == null) Long.MAX_VALUE else targetUs
            val frame =
                NativeMediaOutputPolicy.frame(
                    checkedNativeRead(NativeMediaEngine.nativeRead(handle, source, null, videoEndAfterUs)),
                    edge,
                )
            if (frame.kind == 0) return previous
            check(frame.kind == 1) { "Unrequested PCM output" }
            if (frame.ptsUs >= targetUs) return frame
            previous = frame.takeIf { it.ptsUs >= 0 }
        }
        return null
    }

    /** Stops worker executors and terminates the disposable isolated process rather than reusing parser state. */
    override fun onDestroy() {
        codec.shutdownNow()
        watchdog.shutdownNow()
        super.onDestroy()
        if (Process.isIsolated()) Process.killProcess(Process.myPid())
    }

    private companion object {
        const val WAVEFORM_WORK_MS = 30000L
        const val MAX_READS = 500000
    }
}

/** Accept only automatic AV operations and read the color intent after validating the request kind. */
private fun playbackColorsFor(data: Bundle): Boolean? =
    when (data.getInt("operation")) {
        MediaDecodePolicy.PROBE -> data.getBoolean("playbackColors")
        MediaDecodePolicy.WAVEFORM -> false
        else -> null
    }

/** Leave the final watchdog armed through receipt acknowledgment and process retirement. */
private fun ScheduledExecutorService.armWatchdog(limit: Long): ScheduledFuture<*> =
    schedule({ Process.killProcess(Process.myPid()) }, limit, TimeUnit.MILLISECONDS)

/** Requires a real bounded selected file and an offset/length wholly inside that descriptor. */
private fun validSelectedMediaRange(
    input: ParcelFileDescriptor,
    offset: Long,
    length: Long,
): Boolean = input.statSize in 1..MAX_MEDIA_SOURCE_BYTES && validMediaRange(input.statSize, offset, length)

/** A paused seek acknowledges its bounded attempt; a refused attempt never invents a new frame. */
internal class RawAvPausedSeekRequest(
    val target: RawAvPosterTarget,
    val completion: SettableFuture<Void?>,
    val explicit: Boolean = true,
) {
    /**
     * Completes the exact seek future on acceptance or cancels it on refusal without interruption.
     */
    fun finish(accepted: Boolean) {
        if (accepted) completion.set(null) else completion.cancel(false)
    }
}

internal interface RawAvPausedPosterOwner {
    /**
     * Waits for initial preparation before sharing its automatic decode lane; cancellation may propagate.
     */
    fun awaitPrepared()

    /**
     * Tests whether a paused target still belongs to the current source, seek and position.
     */
    fun posterCurrent(target: RawAvPosterTarget): Boolean

    /** True transfers ownership of any returned poster; false leaves recycling to the helper. */
    fun posterResult(
        request: RawAvPausedSeekRequest,
        probe: MediaProbe?,
        missing: FileNotFoundException? = null,
    ): Boolean
}

/** One in-flight automatic request and one conflated target; no playback lane or focus ownership. */
internal class RawAvPausedPoster(
    private val context: Context,
    private val uri: Uri,
    scope: CoroutineScope,
    private val owner: RawAvPausedPosterOwner,
) {
    private val requests = Channel<RawAvPausedSeekRequest>(Channel.CONFLATED)

    init {
        scope.launch {
            for (request in requests) attempt(request)
        }
    }

    /**
     * Offers a target to the conflated producer; only its latest queued request is retained.
     */
    fun submit(request: RawAvPausedSeekRequest) {
        requests.trySend(request)
    }

    /**
     * Checks preparation and target currency before probing, then lets the owner accept the result.
     * Refusal recycles the returned poster and cancels that request without replacing the prior frame.
     */
    @Suppress("TooGenericExceptionCaught") // Bounded optional poster refusal preserves the prior frame and duration.
    private fun attempt(request: RawAvPausedSeekRequest) {
        var probe: MediaProbe? = null
        var accepted = false
        try {
            // Initial preparation owns the same automatic lane; never race it with a second request.
            owner.awaitPrepared()
            if (!request.completion.isCancelled && owner.posterCurrent(request.target)) {
                probe = IsolatedMediaDecoder.probeUriAt(context.contentResolver, uri, request.target.positionMs)
            }
            accepted = owner.posterResult(request, probe)
        } catch (_: CancellationException) {
            // Stop may cancel the preparation future; that request is refused without killing this producer.
            accepted = owner.posterResult(request, null)
        } catch (missing: FileNotFoundException) {
            accepted = owner.posterResult(request, null, missing)
        } catch (_: Exception) {
            accepted = owner.posterResult(request, null)
        } finally {
            if (!accepted) probe?.poster?.recycle()
            if (!accepted) request.finish(false)
        }
    }
}
