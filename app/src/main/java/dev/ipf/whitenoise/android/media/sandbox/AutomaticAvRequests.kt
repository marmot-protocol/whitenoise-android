package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import dev.ipf.whitenoise.android.media.sandbox.IsolatedAutomaticAvTransport.Operation
import java.io.File
import java.util.concurrent.TimeUnit

/** Prepares selected media resources and adopts bounded output from the automatic process owner. */
@Suppress("TooManyFunctions") // Keep every selected-source lease and its output validation together.
internal class AutomaticAvRequests(
    private val transport: IsolatedAutomaticAvTransport,
    private val parentResources: MediaParentResources,
    lane: AutomaticAvLane,
) {
    private val files = AutomaticAvFileQueue(lane)

    /**
     * Probe one selected local file for bounded automatic metadata and an optional poster, in its caller's
     * conversation or draft [domain] if it has one. As in every request here, [wanted] replaces the time limit on
     * the wait in line, never the one on the decode.
     */
    fun probe(
        file: File,
        edge: Int,
        poster: Boolean,
        domain: AutomaticAvDomain? = null,
        wanted: (() -> Boolean)? = null,
    ): MediaProbe? {
        if (domain == null) return probeAlone(file, edge, poster, wanted)
        return trustedFile(file, domain, MediaDecodeRequest(edge, poster, MediaDecodePolicy.PROBE), wanted)?.probe
    }

    /** Probe a file without a domain, on a worker it shares with no other file. */
    private fun probeAlone(
        file: File,
        edge: Int,
        poster: Boolean,
        wanted: (() -> Boolean)?,
    ): MediaProbe? {
        val session = transport.activeSession() ?: return null
        var startupTimedOut = false

        fun attempt() =
            transport.serialized(session, wanted = wanted) { ticket ->
                if (wanted?.invoke() == false) return@serialized null
                withMediaFile(ticket, file, "probe:$edge:$poster") { input ->
                    probeInput(ticket, input, MediaDecodeRequest(edge, poster, MediaDecodePolicy.PROBE))
                }.also { startupTimedOut = ticket.startupTimedOut }
            }

        val result = attempt()
        return if (startupTimedOut && wanted?.invoke() == true) attempt() else result
    }

    /** Stage bounded encoded bytes for the automatic probe and retain their ownership through cleanup. */
    fun probeBytes(
        bytes: ByteArray,
        edge: Int,
        poster: Boolean,
        wanted: (() -> Boolean)? = null,
    ): MediaProbe? =
        transport.serialized(wanted = wanted) { ticket ->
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
        wanted: (() -> Boolean)? = null,
    ): MediaProbe? {
        val selected = transport.activeSession()?.takeIf { positionMs in 0..MAX_MEDIA_DURATION_MS } ?: return null
        return transport.serialized(selected, wanted = wanted) { ticket ->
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
        wanted: (() -> Boolean)? = null,
    ): AutomaticAvFileOutput? {
        val session = transport.activeSession() ?: return null
        val waveform = request.operation == MediaDecodePolicy.WAVEFORM
        val key = if (waveform) "waveform" else "probe:${request.edge}:${request.option}"
        val call = AutomaticAvFileQueue.Call(session, domain, file, request, key)
        val deadline = if (waveform) MediaDecodePolicy.WAVEFORM_DEADLINE_MS else MediaDecodePolicy.DEADLINE_MS
        return files.await(call) {
            val result =
                transport.serialized(session, deadline, request = call, wanted = wanted) { ticket ->
                    queuedInput(ticket, call, wanted != null)
                }
            // The follower starts waiting before bind. Allow the leader to publish a timeout at the deadline.
            val wait = if (wanted == null) deadline else deadline + MediaDecodePolicy.RETRY_RESERVE_MS
            val outcome = if (result == null && !call.stranded) files.awaitOutcome(call, wait) else null
            when {
                result != null -> result
                call.stranded || outcome?.retry == true -> retryAlone(session, deadline, call, wanted)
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
        wanted: (() -> Boolean)?,
    ): AutomaticAvFileOutput? =
        transport.serialized(session, deadline, afterRetirement = true, wanted = wanted) { ticket ->
            if (wanted?.invoke() == false) return@serialized null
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
        onScreen: Boolean,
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
            // A late start exposed neither file. Use the same single independent turn as a stranded leader.
            call.stranded = result == null && (ticket.firstReplied || (onScreen && ticket.startupTimedOut))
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

    /**
     * Copy only bounded validated pixels into caller ownership and recycle allocations if the account becomes
     * stale.
     */
    private fun copyPixels(
        ticket: Operation,
        result: Bundle,
        output: SharedMemory,
        edge: Int,
    ): Bitmap? = MediaDecodeReply.copyPixelsFromSharedMemory(result, output, edge) { transport.current(ticket) }
}
