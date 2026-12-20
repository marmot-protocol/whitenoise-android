@file:Suppress("MagicNumber") // Fixed PCM units, renderer clocks and Player protocol constants.

package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Future
import kotlin.math.ceil

internal interface RawAvRenderOwner {
    /**
     * Snapshots current source/control generations and presentation settings for the renderer.
     */
    fun intent(): RawAvPlaybackIntent

    /** Waits for admitted preparation before opening a streaming source. */
    fun awaitPrepared()

    /** Offers stream metadata for one activation. */
    fun opened(
        info: AvStreamInfo,
        activation: Long,
    )

    /** Acknowledges the stream seek and clock reset for this generation. */
    fun seeked(
        activation: Long,
        seek: Long,
    )

    /**
     * Offers ownership of one raw bitmap for the exact activation/seek pair.
     * True adopts the bitmap; false leaves recycling to the renderer.
     */
    fun frame(
        bitmap: Bitmap,
        rotation: Int,
        activation: Long,
        seek: Long,
    ): Boolean

    /** Carries frame PTS without changing existing test owners' four-argument ownership contract. */
    fun frame(
        bitmap: Bitmap,
        rotation: Int,
        activation: Long,
        seek: Long,
        timestampUs: Long,
    ): Boolean = frame(bitmap, rotation, activation, seek)

    /** No frame could satisfy this generation before the selected video track ended. */
    fun videoExhausted(
        activation: Long,
        seek: Long,
    ) = Unit

    /** Offers terminal position in microseconds for this generation. */
    fun ended(
        activation: Long,
        seek: Long,
        endUs: Long,
    )

    /**
     * Offers a typed failure for one activation and, when known, its seek generation.
     */
    fun failed(
        activation: Long,
        seek: Long?,
        failure: IOException,
    )
}

/** One persistent caller drives raw PCM and video output for the selected source. */
@Suppress("TooManyFunctions", "LongParameterList")
internal class RawAvRenderSession(
    private val context: Context,
    private val uri: Uri,
    private val wantVideo: Boolean,
    private val wantAudio: Boolean,
    private val owner: RawAvRenderOwner,
    private val frameBitmaps: RawVideoBitmaps = RawVideoBitmaps.Fresh,
    private val streamOpener: () -> RawAvStream = {
        IsolatedRawAvStream(IsolatedAvStream.openUri(context, uri, wantVideo, wantAudio))
    },
    private val audioControlExecutor: Executor = RawAudioTeardown.audioControlExecutor,
    private val cleanupExecutor: Executor = RawAudioTeardown.cleanupExecutor,
    private val pcmFactory: (Int, Int, AudioAttributes) -> RawPcmSink = ::RawPcmOutput,
) {
    /** Set once by the engine before its worker starts; null leaves ordinary playback diagnostics disabled. */
    var observation: RawAvPlaybackObservation? = null

    private val clockLock = Any()
    private var audioAnchorUs = 0L
    private var wallAnchorUs = 0L
    private var wallStartedMs = 0L
    private var clockSpeed = 1f
    private var sourceHasAudio = false
    private var outputGain = 1f
    private var cancelledRun = -1L
    private var audioSeekFloor = -1L
    private var operationSeek: Long? = null
    private var eofWallClock = false

    @Volatile private var stream: RawAvStream? = null

    // The paused worker of this exact source; only run() parks it and only run()/close() take it.
    private var parked: RawAvStream? = null
    private var closed = false
    private var startedRun = -1L
    private var refusedThrough = -1L
    private var pendingPcmTeardown: Future<*>? = null

    @Volatile private var pcm: RawPcmSink? = null

    @Volatile var activeRun = -1L
        private set

    @Volatile var appliedSeek = -1L
        private set

    /** Samples only the currently owned real PCM sink, without exposing the device through UI getters. */
    fun observeAudio(observation: RawAvPlaybackObservation) {
        synchronized(clockLock) { (pcm as? RawPcmOutput)?.observeAudio(observation, activeRun, appliedSeek) }
    }

    /**
     * Reads media time in microseconds under the clock lock.
     * Uses played PCM while audio is active and the elapsed-time anchor for silent or drained audio.
     */
    fun positionUs(): Long =
        synchronized(clockLock) {
            if (sourceHasAudio && !eofWallClock) {
                audioAnchorUs + (pcm?.positionUs() ?: 0)
            } else {
                RawAvTiming.wallPosition(wallAnchorUs, wallStartedMs, SystemClock.elapsedRealtime(), clockSpeed)
            }
        }

    /** Retires the current run and detaches its PCM sink; hardware sinks tear down off Main. */
    fun pause(): RawOutputFailure? = detachPcm(pauseFirst = true) { cancelledRun = activeRun }

    /** Pauses output, then closes running and parked streams off Main when invoked on UI. */
    fun close(): RawOutputFailure? =
        try {
            pause()
        } finally {
            val retired =
                synchronized(clockLock) {
                    closed = true
                    parked.also { parked = null }
                }
            closeStreamsOffMainIfMain(retired, stream, cleanupExecutor)
        }

    /** Retires the parked worker and refuses parking for every activation started so far. */
    fun retireWorker() {
        val retired =
            synchronized(clockLock) {
                refusedThrough = maxOf(refusedThrough, startedRun)
                parked.also { parked = null }
            }
        closeStreamsOffMainIfMain(retired, null, cleanupExecutor)
    }

    /** Takes the parked worker only if it still serves this owner's current account generation. */
    private fun takeParked(activation: Long): RawAvStream? {
        val candidate =
            synchronized(clockLock) {
                startedRun = maxOf(startedRun, activation)
                parked.also { parked = null }
            }
        val claimed = candidate?.takeIf { it.unpark() }
        if (claimed == null) candidate?.close()
        return claimed
    }

    /** Parks one healthy stream, replacing none: run() is serial and takes the parked worker first. */
    private fun park(
        selected: RawAvStream,
        activation: Long,
    ) {
        val accepted =
            synchronized(clockLock) {
                if (closed || parked != null || activation <= refusedThrough) {
                    false
                } else {
                    parked = selected
                    true
                }
            }
        if (accepted) selected.park(PARKED_IDLE_MS) else selected.close()
    }

    /**
     * Applies gain under the clock lock and retains it for future sinks; returns typed device refusal.
     */
    fun volume(value: Float): RawOutputFailure? =
        applyControl("volume") {
            pcm?.volume(value)
            outputGain = value
        }

    /** Revokes old output before publishing a seek, detaching hardware teardown off Main. */
    fun revokeAudioBefore(seek: Long): RawOutputFailure? = detachPcm(pauseFirst = false) { audioSeekFloor = seek }

    /** Detaches [pcm] under [clockLock] and records any pending hardware teardown before dispatching. */
    private fun detachPcm(
        pauseFirst: Boolean,
        updateClockState: () -> Unit,
    ): RawOutputFailure? {
        var task: java.util.concurrent.FutureTask<Unit>? = null
        val selected =
            synchronized(clockLock) {
                updateClockState()
                val current = pcm
                pcm = null
                if (current?.offMainTeardown == true) {
                    task = hardwarePcmTeardownTask(current, pauseFirst).also { pendingPcmTeardown = it }
                }
                current
            }
        return teardownPcmSink(selected, pauseFirst, audioControlExecutor, task)
    }

    /** Caller holds the clock lock, which also fences adoption and device writes. */
    private fun closePcm() {
        val selected = pcm
        pcm = null
        selected?.close()
    }

    /**
     * Applies the rate under the clock lock and reanchors elapsed time without a position jump.
     */
    fun speed(value: Float): RawOutputFailure? =
        applyControl("speed") {
            pcm?.speed(value)
            wallAnchorUs = positionUs()
            wallStartedMs = SystemClock.elapsedRealtime()
            clockSpeed = value
        }

    /**
     * Serializes a sink/clock control and converts platform exceptions to output failures.
     */
    @Suppress("TooGenericExceptionCaught") // A validated device control may still be refused by AudioTrack.
    private fun applyControl(name: String, action: () -> Unit): RawOutputFailure? =
        try {
            synchronized(clockLock) { action() }
            null
        } catch (failure: Exception) {
            RawOutputFailure("Raw audio $name refused", failure)
        }

    // A raw renderer failure retires the exact stream without invalidating source bytes.

    /**
     * Owns one isolated stream and sink through cleanup for a single playback activation.
     * Only failures still matching live activation/seek intent are reported to the owner.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun run(activation: Long) {
        var selected: RawAvStream? = null
        var reusable = false
        try {
            operationSeek = null
            if (!awaitPreparedIfCurrent(owner, activation, ::valid)) return
            // A resumed activation seeks the parked worker; the first applied seek below always runs.
            selected = takeParked(activation) ?: streamOpener()
            observation?.let { selected.observeReady(it, activation) }
            stream = selected
            activeRun = activation
            val info = selected.info
            synchronized(clockLock) { sourceHasAudio = wantAudio && info.hasAudio }
            owner.opened(info, activation)
            consumeFrames(info, activation, { track -> selected.read(track, frameBitmaps) }, selected::seek)
            reusable = true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (valid(activation, operationSeek)) {
                owner.failed(activation, operationSeek, rawPlaybackFailure(failure))
            }
        } catch (failure: OutOfMemoryError) {
            if (valid(activation, operationSeek)) {
                owner.failed(activation, operationSeek, IOException("Raw playback output memory unavailable", failure))
            }
        } finally {
            if (stream === selected) stream = null
            synchronized(clockLock) { closePcm() }
            activeRun = -1L
            appliedSeek = -1L
            // Any failure retires the worker; a paused or ended run keeps it for this source only.
            selected?.let { if (reusable) park(it, activation) else it.close() }
        }
    }

    /**
     * Parent-only finite reader seam; production passes the exact owned isolated stream methods.
     * Ownership/preroll retries and final EOF exit keep bitmap and PCM cleanup under this exact owner.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth", "LoopWithTooManyJumpStatements")
    internal suspend fun consumeFrames(
        info: AvStreamInfo,
        activation: Long,
        read: (Int) -> AvStreamFrame,
        seek: (Long) -> Unit,
    ) {
        synchronized(clockLock) { sourceHasAudio = wantAudio && info.hasAudio }
        val videoEnded = !wantVideo || !info.hasVideo
        val progress = RawAvRenderProgress(owner.intent().positionUs, videoEnded, !wantAudio || !info.hasAudio)
        try {
            while (valid(activation)) {
                val intent = owner.intent()
                if (appliedSeek != intent.seek) {
                    progress.clearVideo()
                    progress.audio = null
                    progress.targetUs = intent.positionUs
                    applySeek(intent, seek)
                    progress.videoEnded = !wantVideo || !info.hasVideo
                    progress.audioEnded = !wantAudio || !info.hasAudio
                    progress.lastVideoPts = -1
                    progress.audioEndUs = progress.targetUs
                    progress.prerollAudioUs = Long.MIN_VALUE
                }
                if (!valid(activation, appliedSeek)) continue
                operationSeek = appliedSeek
                if (progress.video == null && !progress.videoEnded) {
                    when (val frame = read(AvStreamProtocol.VIDEO_TRACK)) {
                        is AvStreamFrame.Video -> {
                            if (!valid(activation, appliedSeek)) {
                                frame.bitmap.recycle()
                            } else if (frame.timestampUs < progress.targetUs) {
                                progress.replacePreroll(frame)
                                drainPrerollAudio(progress, frame.timestampUs, activation, read)
                            } else {
                                progress.queueVideo(frame)
                            }
                        }
                        AvStreamFrame.VideoEnd -> {
                            progress.videoEnded = true
                            progress.video = progress.takePreroll()
                            if (progress.video == null) owner.videoExhausted(activation, appliedSeek)
                        }
                        else -> throw IOException("Unexpected output from preferred video read")
                    }
                    if (progress.video == null && !progress.videoEnded) continue
                }
                val nextVideo = progress.video
                if (nextVideo != null) {
                    if (!valid(activation, appliedSeek)) continue
                    // Before owner.frame is called, this coroutine alone owns and must recycle the bitmap on failure.
                    var ready = false
                    try {
                        ready = nextVideo.timestampUs < progress.targetUs ||
                            waitForVideo(nextVideo.timestampUs, activation, progress, read)
                    } finally {
                        progress.advanceVideo()
                        if (!ready) nextVideo.bitmap.recycle()
                    }
                    if (ready) {
                        // Once invoked, the owner may retain the bitmap even if its callback throws.
                        if (progress.lastVideoPts >= 0 && nextVideo.timestampUs > progress.lastVideoPts) {
                            progress.lastVideoDelta = nextVideo.timestampUs - progress.lastVideoPts
                        }
                        progress.lastVideoPts = nextVideo.timestampUs
                        val adopted =
                            owner.frame(
                                nextVideo.bitmap,
                                info.rotationDegrees,
                                activation,
                                appliedSeek,
                                nextVideo.timestampUs,
                            )
                        if (!adopted) nextVideo.bitmap.recycle()
                    }
                } else if (!progress.audioEnded || progress.audio != null) {
                    feedAudioStep(progress, activation, read)
                }
                if (progress.videoEnded && progress.audioEnded && progress.audio == null) {
                    finishFrames(info, activation, progress)
                    break
                }
            }
        } finally {
            progress.clearVideo()
            progress.audio = null
        }
    }

    /** Discard only pre-target PCM; retain one crossing-target suffix through the existing clip/adoption owner. */
    private fun drainPrerollAudio(
        progress: RawAvRenderProgress,
        discardedVideoUs: Long,
        activation: Long,
        read: (Int) -> AvStreamFrame,
    ) {
        while (needsPrerollAudio(progress, discardedVideoUs, activation)) {
            val frame = read(AvStreamProtocol.AUDIO_TRACK)
            if (!valid(activation, appliedSeek)) {
                if (frame is AvStreamFrame.Video) frame.bitmap.recycle()
                return
            }
            when (frame) {
                is AvStreamFrame.Audio -> {
                    progress.prerollAudioUs = maxOf(progress.prerollAudioUs, frame.timestampUs)
                    adoptPcm(frame, progress, activation)
                }
                AvStreamFrame.AudioEnd -> progress.audioEnded = true
                is AvStreamFrame.Video -> {
                    frame.bitmap.recycle()
                    throw IOException("Unexpected video from preroll audio read")
                }
                else -> throw IOException("Unexpected output from preroll audio read")
            }
        }
    }

    /**
     * Requires preroll audio only while its live generation has not reached the discarded video timestamp.
     */
    private fun needsPrerollAudio(
        progress: RawAvRenderProgress,
        discardedVideoUs: Long,
        activation: Long,
    ): Boolean {
        if (!sourceHasAudio || !valid(activation, appliedSeek)) return false
        return !progress.audioEnded && progress.audio == null && progress.prerollAudioUs < discardedVideoUs
    }

    /**
     * Feeds audio until the buffered media horizon covers the next video timestamp or audio drains.
     * All timestamps and the 1 ms horizon tolerance are expressed in microseconds.
     */
    private suspend fun ensureAudioForVideo(
        progress: RawAvRenderProgress,
        timestampUs: Long,
        activation: Long,
        read: (Int) -> AvStreamFrame,
    ) {
        while (sourceHasAudio && !eofWallClock && valid(activation, appliedSeek)) {
            pumpAudio(progress)
            if (eofWallClock) return
            val horizon = synchronized(clockLock) { audioAnchorUs + (pcm?.bufferedPositionUs() ?: 0) }
            if (timestampUs <= horizon + 1000) return
            feedAudioStep(progress, activation, read)
        }
    }

    /** Freezes the existing presentation reserve and extends it toward the mixer in the same snapshot. */
    private fun audioReserve(timestampUs: Long): RawAvAudioReserve =
        synchronized(clockLock) {
            val reserveUs = ceil(AUDIO_RESERVE_US * clockSpeed.toDouble()).toLong()
            val presentedUs = positionUs()
            val mixerUs = pcm?.let { audioAnchorUs + it.mixerPositionUs } ?: presentedUs
            val baselineUs = maxOf(timestampUs, presentedUs) + reserveUs
            RawAvAudioReserve(baselineUs, mixerUs + reserveUs)
        }

    /** Uses written PCM credits to fill spare device capacity without waiting on backpressure. */
    private suspend fun refillAudioReserve(
        progress: RawAvRenderProgress,
        reserve: RawAvAudioReserve,
        activation: Long,
        read: (Int) -> AvStreamFrame,
    ) {
        while (sourceHasAudio && !eofWallClock && valid(activation, appliedSeek)) {
            pumpAudio(progress)
            if ((progress.audioEnded && progress.audio == null) || progress.audioReserveDeferred) return
            val bufferedUs =
                synchronized(clockLock) {
                    val sink = pcm
                    audioAnchorUs + maxOf(sink?.bufferedPositionUs() ?: 0, sink?.writtenPositionUs() ?: 0)
                }
            if (bufferedUs >= reserve.targetUs) break
            val track = reserve.trackFor(bufferedUs)
            if (!feedAudioStep(progress, activation, read, waitOnBackpressure = false, track = track)) return
        }
    }

    /**
     * Writes one bounded quantum or less, keeping separate offsets for gap silence and media bytes.
     * Returns whether input credit advanced. Optional reserve reads and writes can defer.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ThrowsCount", "ReturnCount") // Deferred reads exit early.
    private suspend fun feedAudioStep(
        progress: RawAvRenderProgress,
        activation: Long,
        read: (Int) -> AvStreamFrame,
        waitOnBackpressure: Boolean = true,
        track: Int = AvStreamProtocol.AUDIO_TRACK,
    ): Boolean {
        if (!valid(activation, appliedSeek)) return false
        if (progress.audio == null && !progress.audioEnded) {
            when (val frame = read(track)) {
                is AvStreamFrame.Audio -> adoptPcm(frame, progress, activation)
                AvStreamFrame.AudioEnd -> progress.audioEnded = true
                AvStreamFrame.AudioDeferred -> {
                    check(track == AvStreamProtocol.AUDIO_RESERVE_TRACK)
                    progress.audioReserveDeferred = true
                    return false
                }
                is AvStreamFrame.Video -> {
                    frame.bitmap.recycle()
                    throw IOException("Unexpected video from preferred audio read")
                }
                else -> throw IOException("Unexpected output from preferred audio read")
            }
        }
        val pending = progress.audio
        val sink = pcm
        var acceptedInput = false
        if (pending != null && sink != null && valid(activation, appliedSeek)) {
            val frames = pending.frame.sampleRate / 100
            val frameBytes = pending.frame.channels * 2
            val count: Int
            val accepted: Int
            if (pending.gapFrames > 0) {
                val silent = pending.silence ?: ByteArray(frames * frameBytes).also { pending.silence = it }
                count = minOf(pending.gapFrames, frames.toLong()).toInt() * frameBytes
                accepted = synchronized(clockLock) { if (pcm === sink) sink.write(silent, 0, count) else 0 }
                if (accepted !in 0..count || accepted % frameBytes != 0) {
                    throw RawOutputFailure("Raw audio accepted invalid input credit")
                }
                pending.gapFrames -= accepted / frameBytes
            } else {
                count = minOf(pending.limit - pending.offset, frames * frameBytes)
                accepted =
                    synchronized(clockLock) {
                        if (pcm === sink) sink.write(pending.frame.bytes, pending.offset, count) else 0
                    }
                if (accepted !in 0..count || accepted % frameBytes != 0) {
                    throw RawOutputFailure("Raw audio accepted invalid input credit")
                }
                pending.offset += accepted
                if (pending.offset == pending.limit) {
                    val acceptedBytes = pending.limit - pending.initialOffset
                    val startUs = pending.timestampUs
                    val audioEnd = RawAvTiming.pcmEnd(startUs, acceptedBytes, sink.sampleRate, sink.channels)
                    progress.audioEndUs = maxOf(progress.audioEndUs, audioEnd)
                    progress.audio = null
                }
            }
            acceptedInput = accepted > 0
            if (accepted == 0 && waitOnBackpressure) {
                delay(scaledAudioBackpressureDelayMs(sink.bufferedPositionUs(), sink.positionUs(), clockSpeed))
            }
        } else if (progress.audioEnded && waitOnBackpressure) {
            delay(15)
        }
        pumpAudio(progress)
        return acceptedInput
    }

    /** Clips pre-seek PCM, checks layout, and retains partial-write suffixes with frame-counted silence gaps. */
    private fun adoptPcm(
        frame: AvStreamFrame.Audio,
        progress: RawAvRenderProgress,
        activation: Long,
    ) {
        val size = frame.bytes.size
        val clipped = RawAvTiming.clipPcm(size, frame.sampleRate, frame.channels, frame.timestampUs, progress.targetUs)
        if (clipped.byteCount == 0 || !valid(activation, appliedSeek)) return
        val sink = pcm ?: createPcm(frame, progress.targetUs, activation) ?: return
        if (sink.sampleRate != frame.sampleRate || sink.channels != frame.channels) {
            throw IOException("Raw audio layout changed")
        }
        val expected = synchronized(clockLock) { audioAnchorUs } + sink.writtenPositionUs()
        val delta = clipped.timestampUs - expected
        val gap = if (delta > 1000) delta * sink.sampleRate / 1_000_000 else 0
        val limit = clipped.offset + clipped.byteCount
        progress.audio = RawAvPendingPcm(frame, clipped.offset, limit, clipped.timestampUs, gap)
    }

    /**
     * Pumps device progress/EOS and returns allowed video lead in microseconds.
     * After audio drains, reanchors an elapsed-time clock so remaining video can advance.
     */
    private fun pumpAudio(progress: RawAvRenderProgress): Long =
        synchronized(clockLock) {
            val sink = pcm
            val ending = progress.audioEnded && progress.audio == null
            val tolerance = sink?.prepareForWait(ending) ?: 1000L
            val drained = ending && (sink == null || sink.drained())
            if (drained && sourceHasAudio && !eofWallClock) {
                wallAnchorUs = positionUs()
                wallStartedMs = SystemClock.elapsedRealtime()
                eofWallClock = true
            }
            tolerance
        }

    /** Waits for device drain and the declared or observed media end. */
    private suspend fun finishFrames(
        info: AvStreamInfo,
        activation: Long,
        progress: RawAvRenderProgress,
    ) {
        while (valid(activation, appliedSeek) && pcm?.drained() == false) {
            pumpAudio(progress)
            delay(15)
        }
        pumpAudio(progress)
        val videoEnd = (progress.lastVideoPts + progress.lastVideoDelta.coerceIn(1000, 1_000_000)).coerceAtLeast(0)
        val observed = maxOf(progress.audioEndUs, videoEnd)
        val endUs = info.durationUs.takeIf { it > 0 } ?: observed
        while (valid(activation, appliedSeek) && !RawAvTiming.videoIsDue(endUs, positionUs())) delay(15)
        if (valid(activation, appliedSeek)) owner.ended(activation, appliedSeek, endUs)
    }

    /** Resets both clock anchors and old PCM while preserving current speed and gain. */
    internal fun applySeek(
        intent: RawAvPlaybackIntent,
        seek: (Long) -> Unit,
    ) {
        operationSeek = intent.seek
        synchronized(clockLock) { closePcm() }
        seek(intent.positionUs)
        synchronized(clockLock) {
            audioAnchorUs = intent.positionUs
            wallAnchorUs = intent.positionUs
            wallStartedMs = SystemClock.elapsedRealtime()
            // Accepted controls survive a blocked seek; never restore its older intent snapshot.
            eofWallClock = false
        }
        appliedSeek = intent.seek
        owner.seeked(intent.activation, intent.seek)
    }

    /**
     * Creates and configures one sink before adoption under the clock lock.
     * A canceled activation refuses adoption; every created but unadopted sink receives a best-effort
     * close attempt, with cleanup exceptions suppressed.
     */
    @Suppress("TooGenericExceptionCaught") // A refused new device output must close before it can be adopted.
    internal fun createPcm(
        frame: AvStreamFrame.Audio,
        anchorUs: Long,
        activation: Long,
    ): RawPcmSink? {
        val attributes = owner.intent().attributes
        awaitPendingPcmTeardown(synchronized(clockLock) { pendingPcmTeardown }, audioControlExecutor)
        var created: RawPcmSink? = null
        var adopted = false
        try {
            val output = pcmFactory(frame.sampleRate, frame.channels, attributes)
            created = output
            synchronized(clockLock) {
                if (cancelledRun == activation || appliedSeek < audioSeekFloor) return null
                output.speed(clockSpeed)
                output.volume(outputGain)
                output.play()
                audioAnchorUs = anchorUs
                pcm = output
                adopted = true
            }
            return output
        } catch (failure: Exception) {
            throw RawOutputFailure("Raw audio initialization refused", failure)
        } finally {
            if (!adopted) created?.let { runCatching { it.close() } }
        }
    }

    /**
     * Checks live playing activation and, when supplied, seek identity against a fresh owner intent.
     */
    private fun valid(
        activation: Long,
        seek: Long? = null,
    ): Boolean =
        owner.intent().let {
            RawAvGeneration(activation, seek ?: 0).accepts(
                RawAvGeneration(it.activation, it.seek),
                it.alive,
                it.playing,
                seek != null,
            )
        }

    /**
     * Pumps audio while waiting for a microsecond timestamp within device priming tolerance.
     * Returns false when activation or seek is superseded, leaving bitmap cleanup to the caller.
     */
    private suspend fun waitForVideo(
        timestampUs: Long,
        activation: Long,
        progress: RawAvRenderProgress,
        read: (Int) -> AvStreamFrame,
    ): Boolean {
        ensureAudioForVideo(progress, timestampUs, activation, read)
        progress.audioReserveDeferred = false
        val reserve = audioReserve(timestampUs)
        refillAudioReserve(progress, reserve, activation, read)
        while (valid(activation, appliedSeek)) {
            var tolerance = pumpAudio(progress)
            var clock = positionUs()
            if (timestampUs > clock + tolerance) {
                refillAudioReserve(progress, reserve, activation, read)
                if (!valid(activation, appliedSeek)) break
                tolerance = pumpAudio(progress)
                clock = positionUs()
            }
            if (timestampUs <= clock + tolerance) return true
            delay((((timestampUs - clock - 2_000L) / clockSpeed.coerceAtLeast(0.5f)) / 1_000f).toLong().coerceIn(2, 25))
        }
        return false
    }

    private companion object {
        const val AUDIO_RESERVE_US = 100_000L

        /** A paused worker beyond this idle time is retired; resuming later starts a new worker. */
        const val PARKED_IDLE_MS = 30_000L
    }
}
