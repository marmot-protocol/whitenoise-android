package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.media.sandbox.IsolatedAutomaticAvTransport.Operation
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Prepares selected media resources and adopts bounded output from the automatic process owner. */
@Suppress("TooManyFunctions") // Keep every selected-source lease and its output validation together.
internal class AutomaticAvRequests(
    private val transport: IsolatedAutomaticAvTransport,
    private val parentResources: MediaParentResources,
    lane: AutomaticAvLane,
) {
    private val files = AutomaticAvFileQueue(lane)

    /** Probe one selected local file for bounded automatic metadata and an optional poster. */
    fun probe(
        file: File,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? =
        transport.serialized { ticket ->
            withMediaFile(ticket, file, "probe:$edge:$poster") { input ->
                probeInput(ticket, input, MediaDecodeRequest(edge, poster, MediaDecodePolicy.PROBE))
            }
        }

    /** Stage bounded encoded bytes for the automatic probe and retain their ownership through cleanup. */
    fun probeBytes(
        bytes: ByteArray,
        edge: Int,
        poster: Boolean,
    ): MediaProbe? =
        transport.serialized { ticket ->
            if (bytes.size.toLong() !in 1..MAX_MEDIA_SOURCE_BYTES) return@serialized null
            val digest = MediaDecodeReply.sha256Hex(bytes)
            mediaAttempt(ticket, "probe:$edge:$poster:$digest") {
                val request = MediaDecodeRequest(edge, poster, MediaDecodePolicy.PROBE)
                ticket.session.sources.withInput(bytes) { input -> probeInput(ticket, input, request) }
            }
        }

    /** Request the bounded poster at a specific source time without replacing the selected URI capability. */
    fun probeUriAt(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        positionMs: Long,
        edge: Int,
        playbackColors: Boolean,
    ): MediaProbe? {
        val selected = transport.activeSession()?.takeIf { positionMs in 0..MAX_MEDIA_DURATION_MS } ?: return null
        return transport.serialized(selected) { ticket ->
            selected.sources.withMediaUriInput(resolver, uri) { input ->
                ticket.deadline = android.os.SystemClock.elapsedRealtime() + MediaDecodePolicy.DEADLINE_MS
                val request =
                    MediaDecodeRequest(
                        edge,
                        true,
                        MediaDecodePolicy.PROBE,
                        positionUs = TimeUnit.MILLISECONDS.toMicros(positionMs),
                        playbackColors = playbackColors,
                    )
                probeInput(ticket, input, request)
            }
        }
    }

    /** Validate bounded probe output before adopting metadata or copying pixels from shared memory. */
    @Suppress("MissingUseCall") // The parent lease closes and acknowledges the shared memory.
    private fun probeInput(
        ticket: Operation,
        input: ParcelFileDescriptor,
        request: MediaDecodeRequest,
    ): MediaProbe? {
        val capacity = MediaDecodePolicy.outputCapacity(request.edge) ?: return null
        val bytes = if (request.option) capacity else Int.SIZE_BYTES
        return withParentResource(SharedMemory.create("media-av-pixels", bytes)) { output ->
            val result = transport.exchange(ticket, input, output, request) ?: return@withParentResource null
            readProbe(ticket, output, request, result)
        }
    }

    /** Adopt the validated primitives and copy the bounded pixels, if present. */
    private fun readProbe(
        ticket: Operation,
        output: SharedMemory,
        request: MediaDecodeRequest,
        result: Bundle,
    ): MediaProbe? {
        val poster =
            if (result.getBoolean("pixels")) copyPixels(ticket, result, output, request.edge) ?: return null else null
        return validateMediaProbe(
            MediaProbe(result.getInt("sourceWidth"), result.getInt("sourceHeight"), result.getLong("duration"), poster),
            request.edge,
        )
    }

    /** Return a bounded waveform from the selected local audio file, preserving typed source-refusal evidence. */
    @Suppress("MissingUseCall") // The parent lease closes and acknowledges the shared memory.
    fun waveform(file: File): FloatArray? =
        transport.serialized(deadlineMs = MediaDecodePolicy.WAVEFORM_DEADLINE_MS) { ticket ->
            withMediaFile(ticket, file, "waveform") { input ->
                withParentResource(SharedMemory.create("media-av-waveform", Int.SIZE_BYTES)) { output ->
                    val spec = MediaDecodeRequest(1, false, MediaDecodePolicy.WAVEFORM)
                    transport.exchange(ticket, input, output, spec)?.let(::readWaveform)
                }
            }
        }

    /** Reject missing or invalid waveform samples before adopting them as caller-owned data. */
    private fun readWaveform(result: Bundle): FloatArray? =
        result.getFloatArray("waveform")?.takeIf {
            it.size == dev.ipf.whitenoise.android.audio.AudioWaveformExtractor.BARS &&
                it.all { value -> value.isFinite() && value in 0f..1f }
        }

    /**
     * Uses a paired exchange only with explicit provenance and an equal captured session and domain. A follower
     * whose reply never arrived retries once on its own, after the shared worker's confirmed retirement. So does
     * a leader whose reply had arrived but could not be used, because that retirement outlasted the pair's budget.
     */
    fun trustedFile(
        file: File,
        domain: AutomaticAvDomain,
        request: MediaDecodeRequest,
    ): AutomaticAvFileOutput? {
        val session = transport.activeSession() ?: return null
        val waveform = request.operation == MediaDecodePolicy.WAVEFORM
        val key = if (waveform) "waveform" else "probe:${request.edge}:${request.option}"
        val call = AutomaticAvFileQueue.Call(session, domain, file, request, key)
        val deadline = if (waveform) MediaDecodePolicy.WAVEFORM_DEADLINE_MS else MediaDecodePolicy.DEADLINE_MS
        return files.await(call) {
            val result = transport.serialized(session, deadline, request = call) { ticket -> queuedInput(ticket, call) }
            val outcome = if (result == null && !call.stranded) files.awaitOutcome(call, deadline) else null
            when {
                result != null -> result
                call.stranded || outcome?.retry == true -> retryAlone(session, deadline, call)
                transport.activeSession() === session -> outcome?.output
                else -> null.also { outcome?.output?.discard() }
            }
        }
    }

    /** One attempt on a worker of its own, admitted only once the shared worker's retirement is confirmed. */
    private fun retryAlone(
        session: IsolatedAutomaticAvTransport.Session,
        deadline: Long,
        call: AutomaticAvFileQueue.Call,
    ): AutomaticAvFileOutput? =
        transport.serialized(session, deadline, afterRetirement = true) { ticket ->
            withFileOutput(ticket, call) { selected ->
                val reply = transport.exchange(ticket, selected)?.single()
                ticket.workerRefused = reply?.refused == true
                reply?.bundle?.let { readOutput(ticket, selected, it) }
            }
        }

    /** Prepare the caller's resources before claiming a second request that could need this lane. */
    private fun queuedInput(
        ticket: Operation,
        call: AutomaticAvFileQueue.Call,
    ): AutomaticAvFileOutput? =
        withFileOutput(ticket, call) { first ->
            val second = files.claimNext(call)
            val result =
                if (second == null) {
                    transport.exchange(ticket, first)?.single()
                } else {
                    decodePair(ticket, first, second)
                }
            ticket.workerRefused = result?.refused == true
            // Only a paired exchange records a first reply, and only one that ended unconfirmed returns nothing.
            call.stranded = result == null && ticket.firstReplied
            result?.bundle?.let { readOutput(ticket, first, it) }
        }

    /** A refused second file never starts a second worker on this ticket. */
    private fun decodePair(
        ticket: Operation,
        first: AutomaticAvInput,
        second: AutomaticAvFileQueue.Call,
    ): AutomaticAvResult? {
        var dispatched = false
        var primary: AutomaticAvResult? = null
        var outcome = AutomaticAvFileQueue.Outcome(null)
        try {
            val secondary =
                withFileOutput(ticket, second) { peer ->
                    dispatched = true
                    outcome = AutomaticAvFileQueue.Outcome(null, retry = true)
                    val results = transport.exchange(ticket, first, peer)
                    primary = results?.get(0)
                    val reply = results?.get(1)
                    ticket.workerRefused = reply?.refused == true
                    outcome = AutomaticAvFileQueue.Outcome(null, retry = reply?.responded != true)
                    reply?.bundle?.let { readOutput(ticket, peer, it) }
                }
            if (transport.current(ticket)) outcome = outcome.copy(output = secondary) else secondary?.discard()
        } finally {
            files.finish(second, outcome)
        }
        return if (dispatched) primary else transport.exchange(ticket, first)?.single()
    }

    /** Keep descriptors and separate output mappings leased through confirmed retirement and copying. */
    @Suppress("MissingUseCall") // The parent lease closes and acknowledges the shared memory.
    private fun <T> withFileOutput(
        ticket: Operation,
        call: AutomaticAvFileQueue.Call,
        block: (AutomaticAvInput) -> T?,
    ): T? {
        val capacity = MediaDecodePolicy.outputCapacity(call.request.edge) ?: return null
        val bytes = if (call.request.option) capacity else Int.SIZE_BYTES
        return withMediaFile(ticket, call.file, call.refusalKey) { input ->
            withParentResource(SharedMemory.create("media-av-file", bytes)) { output ->
                block(AutomaticAvInput(input, output, call.request))
            }
        }
    }

    /** A file's reply can only become a poster or waveform after exchange proves worker retirement. */
    private fun readOutput(
        ticket: Operation,
        input: AutomaticAvInput,
        result: Bundle,
    ): AutomaticAvFileOutput? =
        if (input.request.operation == MediaDecodePolicy.WAVEFORM) {
            readWaveform(result)?.let { AutomaticAvFileOutput(waveform = it) }
        } else {
            readProbe(ticket, input.output, input.request, result)?.let { AutomaticAvFileOutput(probe = it) }
        }

    /** Keep the selected file registration alive until the automatic operation and its cleanup finish. */
    private fun <T> withMediaFile(
        ticket: Operation,
        file: File,
        operation: String,
        block: (ParcelFileDescriptor) -> T?,
    ): T? {
        if (!file.isFile || file.length() !in 1..MAX_MEDIA_SOURCE_BYTES) return null
        val key = "$operation:${file.absolutePath}:${file.length()}:${file.lastModified()}"
        return mediaAttempt(ticket, key) {
            withParentResource(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) { input ->
                if (input.statSize !in 1..MAX_MEDIA_SOURCE_BYTES) null else block(input)
            }
        }
    }

    /**
     * Apply account-scoped source refusal policy without turning admission contention into corrupt-media
     * evidence.
     */
    private fun <T> mediaAttempt(
        ticket: Operation,
        key: String,
        block: () -> T?,
    ): T? =
        ticket.session.mediaRefusals.attempt(
            key,
            {
                check(transport.current(ticket) && transport.remaining(ticket) > 0) {
                    "Media session retired or expired"
                }
            },
            { ticket.workerRefused },
            block,
        )

    /** Keep the exact parent-owned resource registered for the complete operation and its acknowledged close. */
    @Suppress("MissingUseCall") // This generic lease is used below and closes the registered capability once.
    private fun <T : AutoCloseable, R> withParentResource(
        value: T,
        block: (T) -> R,
    ): R {
        val owner = parentResources.own(value)
        return owner.use { block(it.value) }
    }

    private fun copyPixels(
        ticket: Operation,
        result: Bundle,
        output: SharedMemory,
        edge: Int,
    ): Bitmap? = MediaDecodeReply.copyPixelsFromSharedMemory(result, output, edge) { transport.current(ticket) }
}

/** A device output refusal says nothing about the validity of the selected compressed source. */
internal class RawOutputFailure(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Coarse demuxer invalid-container refusal from OPEN or READ; MDK owns cache invalidation. */
internal class RawContainerFailure : IOException("Selected media container is malformed")

/** The previous paused frame remains valid and the exact seek can be retried. */
internal class RawPausedSeekFailure(
    val positionMs: Long,
) : IOException("Paused video frame unavailable")

/** Converts only the native demuxer INVALIDDATA marker; all other layouts retain normal validation. */
internal fun checkedNativeRead(values: LongArray): LongArray {
    if (values.size == 1 && values[0] == -1L) throw RawContainerFailure()
    return values
}

/** Reservation failed before this request acquired or handed off any source descriptor. */
internal class MediaAdmissionFailure(
    message: String,
) : IOException(message)

/** Only explicitly attributable parent failures retain their non-source classification. */
internal fun rawPlaybackFailure(failure: Exception): IOException =
    when (failure) {
        is RawOutputFailure -> failure
        is MediaAdmissionFailure -> failure
        else -> IOException("Isolated playback failed", failure)
    }

/**
 * Admits one automatic operation at a time, strictly in arrival order. Every automatic request waits in this one
 * line, whatever it decodes and whether or not it may share a worker, so the request a holder may claim as its
 * partner is the same request admission would serve next.
 */
internal class AutomaticAvLane {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val line = ArrayDeque<Waiter>()
    private var held = false

    /**
     * Joins the back of the line and waits up to [timeoutMs] for a turn. A waiter that names its [request] can
     * instead be claimed by the holder, and then leaves the line without ever holding the lane.
     */
    fun enter(
        timeoutMs: Long,
        request: Any? = null,
    ): Turn =
        lock.withLock {
            val waiter = Waiter(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
            line.addLast(waiter)
            changed.signalAll()
            try {
                var waited = false
                while (!waiter.claimed && blocked(waiter) && !waiter.expired()) {
                    waited = true
                    changed.awaitNanos(waiter.deadline - System.nanoTime())
                }
                when {
                    waiter.claimed -> Turn.CLAIMED
                    // A free lane is taken at once, but a caller that had to wait gets no turn after its deadline.
                    blocked(waiter) || (waited && waiter.expired()) -> Turn.EXPIRED
                    else -> Turn.GRANTED.also { held = true }
                }
            } finally {
                // Leaving for any reason, an interrupt included, moves the line up.
                line.remove(waiter)
                changed.signalAll()
            }
        }

    /** A waiter that is still in line moves only when the lane is free and nobody arrived before it. */
    private fun blocked(waiter: Waiter): Boolean = held || line.first() !== waiter

    /** Ends the holder's turn and admits whoever is first in line. */
    fun leave() =
        lock.withLock {
            held = false
            changed.signalAll()
        }

    /**
     * Offers the holder the request that would be admitted next, waiting up to [collectMs] for one to arrive when
     * the line is empty. [claim] runs under the lane's lock and returns whether it took the request, which then
     * leaves the line. A request further back is never offered, because taking it would serve it ahead of
     * everything that arrived before it. Nor is a waiter whose time in line has run out, even if its thread has
     * not yet woken to leave: it has given up, and a claim would start work nobody is waiting for.
     */
    fun claimNext(
        collectMs: Long,
        claim: (Any) -> Boolean,
    ): Any? =
        lock.withLock {
            var nanos = TimeUnit.MILLISECONDS.toNanos(collectMs)
            while (line.isEmpty() && nanos > 0L) nanos = changed.awaitNanos(nanos)
            val next = line.firstOrNull()?.takeUnless { it.expired() }
            val request = next?.request
            if (next == null || request == null || !claim(request)) {
                null
            } else {
                line.removeFirst()
                next.claimed = true
                changed.signalAll()
                request
            }
        }

    /** How a wait in line ended. */
    enum class Turn { GRANTED, CLAIMED, EXPIRED }

    private class Waiter(
        val request: Any?,
        val deadline: Long,
    ) {
        var claimed = false

        /** Whether the wait this caller allowed itself has run out, on the monotonic clock. */
        fun expired(): Boolean = System.nanoTime() - deadline >= 0L
    }
}

/** How long a new [IsolatedAvStream] opener waits for the previous lane owner to retire; tests shorten it. */
internal object AvStreamReserveTiming {
    @Volatile
    @set:VisibleForTesting
    var deadlineMs: Long = AvStreamProtocol.CALL_DEADLINE_MS
}
