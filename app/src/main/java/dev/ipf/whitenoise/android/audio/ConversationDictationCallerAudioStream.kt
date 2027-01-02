package dev.ipf.whitenoise.android.audio

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val PIPE_RETRY_MILLIS = 10L
private const val REQUEST_POLL_MILLIS = 50L

/** Twice the usual size of a Linux pipe, which is about four seconds of audio. */
private const val PIPE_CAPACITY_BYTES = 128L * 1024

/** A provider may load its speech model before it reads on, so its pipe gets as long as a slow start. */
private const val PIPE_STALL_TIMEOUT_MILLIS = CALLER_AUDIO_START_TIMEOUT_MILLIS

/** One provider request backed by one exact, retryable caller-audio chunk. */
@Suppress("TooManyFunctions")
internal class ConversationDictationCallerAudioStream(
    private val capture: ConversationDictationCallerAudio,
    pipe: ConversationDictationAudioPipe,
    private val buffer: ConversationDictationAudioChunkBuffer,
    private val pipeWriter: ConversationDictationAudioPipeWriter,
    private val onFailure: (ConversationDictationCallerAudioFailure) -> Unit,
    /** Context lengths declared to the provider; null sends the request audio alone. */
    val contextEdges: ConversationDictationContextEdges? = null,
    /** When true, streams live unsealed PCM directly as it is captured instead of waiting for short chunks. */
    val continuousStreaming: Boolean = false,
    /** Decides alone whether this request or the queue has the audio. */
    private val claim: ConversationDictationStreamClaim = ConversationDictationStreamClaim(),
) {
    private val writeEnd = pipe.writeEnd
    private val writtenAudioConsumed = AtomicBoolean(false)
    val providerEnd = pipe.providerEnd

    private val feeding = AtomicBoolean(false)
    private val feedClosed = AtomicBoolean(false)
    private val fullyFed = AtomicBoolean(false)
    private val writtenBytes = AtomicLong(0L)

    /** How the provider ended a request, which decides what an unfinished feed still reports. */
    enum class ProviderTerminal {
        EmptyRecognition,
        Result,
        Failure,
    }

    /** First provider terminal wins; only the feeder acts on it, so claims cannot race settlement. */
    private val providerTerminal = AtomicReference<ProviderTerminal?>(null)
    private val providerReady = AtomicBoolean(false)
    private val feedClosedCallbacks = ConcurrentLinkedQueue<() -> Unit>()
    private val cancelled = AtomicBoolean(false)
    private val captureFailureReported = AtomicBoolean(false)
    private val pipeFailureReported = AtomicBoolean(false)

    private data class FailureIdentity(
        val chunkId: Long,
        val version: String,
    )

    private val failureIdentity = AtomicReference<FailureIdentity?>(null)

    /** A replacement stream still reads the original recorder's time. */
    val recorderStartedAtMillis: Long? get() = capture.recorderStartedAtMillis

    /** Starts the device or feeder once; a sealed capture may only drain retained PCM. */
    fun start(waitForProvider: Boolean = false): Boolean {
        if (!capture.start() || !feeding.compareAndSet(false, true)) return false
        if (!waitForProvider) allowProviderAudio()
        thread(name = "dictation-caller-audio-feed", isDaemon = true, block = ::feed)
        return true
    }

    /** Releases buffered PCM after a verified offline recognizer accepts its queued request. */
    fun allowProviderAudio() {
        providerReady.set(true)
        buffer.wakeFeeders()
    }

    /** Seals the logical capture while this generation continues feeding its owned chunk. */
    fun finishCapture(onClosed: () -> Unit) = capture.finish(onClosed)

    /** Observes closure of the shared microphone capture, including its final partial chunk. */
    fun onCaptureClosed(callback: () -> Unit) = capture.onCaptureClosed(callback)

    /** Registers an exactly-once observer, including when the feeder has already closed. */
    fun onFeedClosed(callback: () -> Unit) {
        if (feedClosed.get()) {
            callback()
        } else {
            feedClosedCallbacks.add(callback)
            if (feedClosed.get() && feedClosedCallbacks.remove(callback)) callback()
        }
    }

    /**
     * Ends an unfinished feed as soon as the provider reports a terminal callback, instead of
     * writing into a dead request until the pipe stalls. The feeder stops at its next poll; a claimed
     * chunk is normally requeued with its exact bytes and failure identity before the callback runs.
     * An empty result on a capture-silent chunk while finishing retains the claim for the controller's
     * final-tail check. After a failure only [callback] reports, because the provider's error names the cause.
     * A fully fed stream is left untouched. Duplicate terminals cannot replace the first.
     */
    fun endFeedAfterProviderTerminal(
        terminal: ProviderTerminal = ProviderTerminal.Result,
        callback: () -> Unit,
    ) {
        val drained = terminal != ProviderTerminal.Failure && pipeDrainedAtTerminal()
        if (!providerTerminal.compareAndSet(null, terminal)) return
        if (drained) writtenAudioConsumed.set(true)
        buffer.wakeFeeders()
        onFeedClosed(callback)
    }

    /** Checks whether the provider finished reading between feeder polls, before its terminal closes the writer. */
    private fun pipeDrainedAtTerminal(): Boolean {
        if (!fullyFed.get() || writtenAudioConsumed.get() || !feedOpen()) return false
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(writeEnd.dup()).use { it.available() == 0 }
        } catch (_: IOException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    /** Releases the acknowledged chunk, with an atomic capture check when only live audio may be released. */
    fun acknowledge(whileRecording: Boolean = false): Boolean {
        if (whileRecording) return capture.acknowledgeWhileRecording(this)
        return settle(requeue = false)
    }

    /** An accepted result covers the entire feed and settles its transcript-span provenance once. */
    fun acknowledge(transcript: String): ConversationDictationAudioSettlement? {
        if (!fullyFed.get()) return null
        val held = claim.release() ?: return null
        val accepted = held.request?.let { buffer.requests.acknowledge(it, transcript) }
        if (accepted == null) held.request?.let { buffer.retry(it.chunk.chunkId) }
        capture.streamSettled(this)
        return accepted
    }

    fun request(): ConversationDictationAudioRequest? = claim.request

    /** A failed feeder retains only retry identity after relinquishing its PCM request. */
    fun requestVersion(): String? = claim.request?.version ?: failureIdentity.get()?.version

    /** Returns capture-side speech evidence for this generation's exact chunk, when claimed. */
    fun containsSpeech(): Boolean? = claim.request?.chunk?.hasSpeech

    /** True only after every byte of this generation's exact chunk was supplied successfully. */
    fun fullyFed(): Boolean = fullyFed.get()

    /** A blank can cover the whole request only after the provider drained the written bytes. */
    fun consumedAllAudio(): Boolean = writtenAudioConsumed.get()

    /** An early mark on a claimed final piece of digital silence covers no speech or intentional punctuation. */
    fun hasUnfinishedSilentTail(): Boolean {
        val chunk = claim.request?.chunk ?: return false
        return !fullyFed.get() && !chunk.hasSpeech && isFinalChunk() && chunk.pcm.all { it == 0.toByte() }
    }

    /** The pipe itself holds the first bytes, so only more than that proves that somebody reads. */
    fun providerReads(): Boolean = writtenBytes.get() > PIPE_CAPACITY_BYTES

    /** Returns the stable identity of this generation's exact claimed chunk. */
    fun chunkId(): Long? = claim.request?.chunk?.chunkId ?: failureIdentity.get()?.chunkId

    /** Checks sealed final ownership without acknowledging or changing retained PCM. */
    fun isFinalChunk(): Boolean = claim.request?.let { buffer.isFinalChunk(it.chunk.chunkId) } == true

    /** Whether a sealed request can still be resolved before offering Retry. */
    fun hasSealedAudio(): Boolean = buffer.hasSealedAudio

    /** Returns this generation’s chunk to the front of the queue without duplicating its byte accounting. */
    fun retry(): Boolean = settle(requeue = true)

    /** Extends a no-speech chunk with following audio before returning it to the queue. */
    fun retryWithFollowingAudio(): Boolean = settle(requeue = true, coalesceFollowingAudio = true)

    /** Requeues the rejected new input with its immediately preceding recognized PCM. */
    fun retryWithContext(): Boolean {
        val owned = claim.request
        val requireContiguous = contextEdges != null
        return if (owned == null ||
            !buffer.requests.canRetryWithContext(owned, requireContiguous) ||
            claim.release() == null
        ) {
            false
        } else {
            val requeued = buffer.requests.retryWithContext(owned, requireContiguous)
            capture.streamSettled(this)
            requeued
        }
    }

    /** Relinquishes the feed once its complete audio is held for alignment in the capture buffer. */
    fun deferPiece(): Boolean {
        val owned = claim.request?.takeIf { fullyFed.get() } ?: return false
        if (!buffer.deferPiece(owned.chunk.chunkId)) return false
        if (claim.release() != null) capture.streamSettled(this)
        return true
    }

    /** Releases a covered piece or gives its exact audio back for Retry. */
    fun settleDeferredPiece(
        chunkId: Long,
        covered: Boolean,
    ): Boolean = buffer.settleDeferredPiece(chunkId, covered)

    /** Requeues a fully heard request as smaller ones when it is long enough to split. */
    fun retryInPieces(): ConversationDictationPauseEvidence? {
        val owned = claim.request?.takeIf { fullyFed.get() } ?: return null
        // A refused split changes nothing, so this stream then still owns its request.
        val evidence = buffer.retryInPieces(owned.chunk.chunkId) ?: return null
        if (claim.release() != null) capture.streamSettled(this)
        return evidence
    }

    /** Closes the feeder and relinquishes its lease, retaining unacknowledged PCM by default. */
    fun cancel(requeue: Boolean = true) {
        cancelled.set(true)
        buffer.wakeFeeders()
        settle(requeue)
        closePipe()
    }

    /** Delivers one typed capture failure to the generation that owns this stream. */
    fun reportFailure(failure: ConversationDictationCallerAudioFailure) {
        val reported =
            if (failure.pipeOnly) {
                pipeFailureReported
            } else {
                captureFailureReported
            }
        if (!cancelled.get() && reported.compareAndSet(false, true)) onFailure(failure)
    }

    /** Takes the next complete request out of the queue, or puts it back when this stream has ended meanwhile. */
    private fun claimRequest(): ConversationDictationAudioRequest? {
        if (!providerReady.get()) return null
        val next = buffer.requests.pollRequest(contextEdges?.trailingBytes ?: 0) ?: return null
        if (claim.take(next)) return next
        buffer.retry(next.chunk.chunkId)
        return null
    }

    private fun claimLiveFeed(): ConversationDictationLiveFeedHandle? {
        val handle = buffer.claimLiveFeed() ?: return null
        if (feedOpen() && claim.takeLive(handle)) return handle
        buffer.releaseLiveFeed(handle.chunkId, handle.feedToken, requeue = true)
        return null
    }

    private fun promoteSealedLive(
        sealed: ConversationDictationAudioRequest,
        feedToken: Long,
    ): Boolean {
        val promoted = claim.take(sealed)
        if (promoted) buffer.adoptSealedLiveFeed(sealed.chunk.chunkId, feedToken)
        return promoted
    }

    private fun canClaimLiveFeed(): Boolean = providerReady.get() && continuousStreaming && contextEdges == null

    /** Waits for audio. A complete request is then in [claim], and a segment that still records is returned. */
    private fun awaitNextFeed(): ConversationDictationLiveFeedHandle? {
        var liveHandle: ConversationDictationLiveFeedHandle? = null
        while (feedOpen() && liveHandle == null && claimRequest() == null) {
            if (canClaimLiveFeed()) liveHandle = claimLiveFeed()
            if (liveHandle == null && feedOpen()) buffer.waitForAudio(REQUEST_POLL_MILLIS)
        }
        return liveHandle
    }

    /** Claims one chunk or live segment, feeds its PCM, and requeues ownership on interruption or disconnect. */
    @Suppress("ReturnCount")
    private fun feed() {
        try {
            val liveHandle = awaitNextFeed()
            val owned = claim.request
            when {
                liveHandle != null -> writeLiveFeed(liveHandle)
                owned == null -> logUnclaimedProviderResult()
                else -> writeChunk(owned)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            settle(requeue = true)
        } catch (failure: ErrnoException) {
            handleWriteErrno(failure)
        } catch (failure: IOException) {
            reportFeedFailure(failure.javaClass.simpleName)
        } catch (_: RuntimeException) {
            reportFeedFailure("RuntimeException")
        } catch (_: OutOfMemoryError) {
            // A copy for the pipe can fail on a full heap. The audio itself is still in the buffer.
            reportFeedFailure("OutOfMemoryError")
        } finally {
            closePipe()
        }
    }

    private fun logUnclaimedProviderResult() {
        if (providerTerminal.get() != null) {
            conversationDictationDiagnostic(
                "event=caller_audio_feed_ended reason=provider_result claimed=false",
            )
        }
    }

    /** Streams unsealed PCM as capture appends it until the segment seals cleanly to EOF. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun writeLiveFeed(handle: ConversationDictationLiveFeedHandle) {
        val sink = writeEnd.fileDescriptor
        var offset = 0
        var totalWritten = 0
        var sealedRequest: ConversationDictationAudioRequest? = null
        while (feedOpen() && sealedRequest == null) {
            when (
                val slice =
                    buffer.readLiveSlice(handle.chunkId, handle.feedToken, offset, REQUEST_POLL_MILLIS) { feedOpen() }
            ) {
                null -> Unit
                ConversationDictationLiveFeedSlice.Cancelled -> {
                    settle(requeue = true)
                    return
                }
                is ConversationDictationLiveFeedSlice.Available -> {
                    val written = writeLivePcmAndWipe(sink, slice.pcm, handle.chunkId, totalWritten) ?: return
                    totalWritten += written
                    offset = slice.nextOffset
                }
                is ConversationDictationLiveFeedSlice.Sealed -> {
                    if (!promoteSealedLive(slice.request, handle.feedToken)) {
                        slice.remainingPcm.fill(0)
                        return
                    }
                    if (slice.remainingPcm.isNotEmpty()) {
                        val written =
                            writeLivePcmAndWipe(sink, slice.remainingPcm, handle.chunkId, totalWritten) ?: return
                        totalWritten += written
                    }
                    sealedRequest = slice.request
                }
            }
        }
        finishLiveFeed(handle, sealedRequest, totalWritten)
    }

    /** Writes one transient live PCM slice to [sink] and wipes the copy immediately afterward. */
    private fun writeLivePcmAndWipe(
        sink: FileDescriptor,
        pcm: ByteArray,
        chunkId: Long,
        totalWritten: Int,
    ): Int? =
        try {
            writeBytesToPipe(sink, pcm, chunkId, totalWritten)
        } finally {
            pcm.fill(0)
        }

    /** Records live-feed completion or requeues an interrupted live claim on early provider exit. */
    private fun finishLiveFeed(
        handle: ConversationDictationLiveFeedHandle,
        completed: ConversationDictationAudioRequest?,
        totalWritten: Int,
    ) {
        if (completed != null) {
            conversationDictationDiagnostic(
                "event=caller_audio_chunk_fed chunk=${completed.chunk.chunkId} " +
                    "first_sample=${completed.chunk.firstSample} " +
                    "last_sample=${completed.chunk.lastSampleExclusive} replay_parts=0 " +
                    "replay_bytes=0 new_bytes=${completed.chunk.pcm.size} " +
                    "leading_context_bytes=0 trailing_context_bytes=0 bytes=$totalWritten",
            )
            finishChunkFeed(completed, totalWritten, completed.chunk.pcm.size)
        } else if (providerTerminal.get() != null && !cancelled.get()) {
            conversationDictationDiagnostic(
                "event=caller_audio_feed_ended reason=provider_result claimed=${totalWritten > 0} bytes=$totalWritten",
            )
            if (totalWritten == 0) {
                settle(requeue = true)
            } else {
                failureIdentity.set(FailureIdentity(handle.chunkId, "${handle.chunkId}:$totalWritten:0"))
                settle(requeue = true) { reportBrokenFeed(ConversationDictationCallerAudioFailure.PipeFailed) }
            }
        } else {
            settle(requeue = true)
        }
    }

    /** Writes [pcm] to [sink] under the pipe-stall bound; returns null after reporting a stall. */
    private fun writeBytesToPipe(
        sink: FileDescriptor,
        pcm: ByteArray,
        chunkId: Long,
        writtenBefore: Int,
    ): Int? {
        var offset = 0
        var stallEnds: Long? = null
        while (feedOpen() && offset < pcm.size) {
            val written =
                try {
                    pipeWriter.write(sink, pcm, offset, pcm.size - offset)
                } catch (failure: ErrnoException) {
                    // A provider that did not read for so long is one that does not answer, even if it hangs up now.
                    if (failure.errno != OsConstants.EAGAIN && !hasCome(stallEnds)) throw failure
                    0
                }
            if (written > 0) {
                offset += written
                writtenBytes.addAndGet(written.toLong())
                stallEnds = null
            } else {
                if (stallEnds == null) stallEnds = capture.elapsedRealtimeMillis() + PIPE_STALL_TIMEOUT_MILLIS
                if (hasCome(stallEnds)) break
                Thread.sleep(PIPE_RETRY_MILLIS)
            }
        }
        // An error that the provider reports during that pause also ends the loop, but the pipe is stalled too.
        val stalled = hasCome(stallEnds) && !cancelled.get() && !retainSilentTerminalClaim()
        if (stalled) {
            conversationDictationDiagnostic(
                "event=caller_audio_write_stalled chunk=$chunkId bytes=${writtenBefore + offset}",
            )
            reportFeedFailure("PipeStalled", ConversationDictationCallerAudioFailure.PipeStalled)
        }
        return offset.takeUnless { stalled }
    }

    /** Whether [deadline] was set, which a first refused write does, and has come. */
    private fun hasCome(deadline: Long?) = deadline != null && capture.elapsedRealtimeMillis() >= deadline

    private fun handleWriteErrno(failure: ErrnoException) {
        // A provider may close its read descriptor as it reports the empty terminal.
        // Only an already registered empty result can retain a silent claim; unrelated write faults requeue.
        if (failure.errno != OsConstants.EPIPE || !retainSilentTerminalClaim()) {
            reportFeedFailure(failure.javaClass.simpleName)
        }
    }

    /** Requeues exact PCM before notifying the controller, even if settlement changed no buffer bytes. */
    private fun reportFeedFailure(
        failureType: String,
        failure: ConversationDictationCallerAudioFailure = ConversationDictationCallerAudioFailure.PipeFailed,
    ) {
        conversationDictationDiagnostic(
            "event=caller_audio_feed_failed type=$failureType action=requeue",
        )
        val live = claim.live
        val identity =
            claim.request?.let { FailureIdentity(it.chunk.chunkId, it.version) }
                ?: live?.let { FailureIdentity(it.chunkId, "${it.chunkId}:live:0") }
        if (identity != null) failureIdentity.set(identity)
        settle(requeue = true) { reportBrokenFeed(failure) }
    }

    /** Stays silent after a provider failure: that error follows and would lose its cause behind this one. */
    private fun reportBrokenFeed(failure: ConversationDictationCallerAudioFailure) {
        if (providerTerminal.get() != ProviderTerminal.Failure) reportFailure(failure)
    }

    /** True when the feed broke off after the provider had received part of the audio. */
    fun feedBrokeOff(): Boolean = failureIdentity.get() != null

    /** Feeds an owned chunk until completion, cancellation, or a bounded nonblocking-write stall. */
    private fun writeChunk(owned: ConversationDictationAudioRequest) {
        val context = contextEdges?.let { buffer.requests.edgeContext(owned, it) ?: return }
        try {
            writeParts(owned, context)
        } finally {
            context?.wipe()
        }
    }

    /** Writes declared leading context, the request audio, then declared trailing context. */
    private fun writeParts(
        owned: ConversationDictationAudioRequest,
        context: ConversationDictationEdgeContext?,
    ) {
        val sink = writeEnd.fileDescriptor
        var totalWritten = 0
        val parts = listOfNotNull(context?.leading) + owned.pcmParts.map { it.pcm } + listOfNotNull(context?.trailing)
        for (pcm in parts) {
            val written = writeBytesToPipe(sink, pcm, owned.chunk.chunkId, totalWritten) ?: return
            totalWritten += written
        }
        conversationDictationDiagnostic(
            "event=caller_audio_chunk_fed chunk=${owned.chunk.chunkId} first_sample=${owned.chunk.firstSample} " +
                "last_sample=${owned.chunk.lastSampleExclusive} replay_parts=${owned.replayParts.size} " +
                "replay_bytes=${owned.replayParts.sumOf { it.pcm.size }} " +
                "new_bytes=${owned.chunk.pcm.size} leading_context_bytes=${context?.leading?.size ?: 0} " +
                "trailing_context_bytes=${context?.trailing?.size ?: 0} bytes=$totalWritten",
        )
        finishChunkFeed(owned, totalWritten, parts.sumOf { it.size })
    }

    /** Marks a complete write fed, or requeues a claim that a provider terminal cut short. */
    private fun finishChunkFeed(
        owned: ConversationDictationAudioRequest,
        totalWritten: Int,
        expectedBytes: Int,
    ) {
        // A terminal that lands during the final write still wins: its result cannot cover this feed.
        if (totalWritten == expectedBytes && feedOpen()) {
            fullyFed.set(true)
            verifyPipeDrained()
        } else if (providerTerminal.get() != null && !cancelled.get()) {
            conversationDictationDiagnostic(
                "event=caller_audio_feed_ended reason=provider_result claimed=true bytes=$totalWritten",
            )
            if (retainSilentTerminalClaim()) {
                // Do not set fullyFed or acknowledge here. Only the controller may release the exact sealed final tail.
                return
            } else if (totalWritten == 0) {
                // An unwritten claim leaves the chunk as if never claimed, so an empty terminal can still recycle.
                settle(requeue = true)
            } else {
                failureIdentity.set(FailureIdentity(owned.chunk.chunkId, owned.version))
                // The result cannot cover a partial feed; the bounded pipe-failure retry replays this chunk.
                settle(requeue = true) { reportBrokenFeed(ConversationDictationCallerAudioFailure.PipeFailed) }
            }
        }
    }

    /** Observes unread bytes without reading the provider's audio or closing the writer before EOF. */
    private fun verifyPipeDrained() {
        try {
            // Android's available() returns the unread count on the pipe's write descriptor.
            ParcelFileDescriptor.AutoCloseInputStream(writeEnd.dup()).use(::waitForPipeDrain)
        } catch (_: IOException) {
            // Unavailable evidence leaves the request eligible for Retry on a blank.
        } catch (_: IllegalStateException) {
            // Cancellation can close the descriptor while this check opens it.
        }
    }

    /** Allows the reader the same stall window as a write, including time to start its decoder. */
    private fun waitForPipeDrain(pipe: ParcelFileDescriptor.AutoCloseInputStream) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PIPE_STALL_TIMEOUT_MILLIS)
        while (feedOpen() && System.nanoTime() - deadline < 0L) {
            if (pipe.available() == 0) {
                if (feedOpen()) writtenAudioConsumed.set(true)
                return
            }
            Thread.sleep(PIPE_RETRY_MILLIS)
        }
    }

    /** Lets a genuine empty result reach the final-tail policy while capture is sealing. */
    private fun retainSilentTerminalClaim(): Boolean {
        val silentFinishingClaim = capture.isFinishing() && containsSpeech() == false
        val active = !cancelled.get() && !claim.released
        return providerTerminal.get() == ProviderTerminal.EmptyRecognition && silentFinishingClaim && active
    }

    /** True while no cancellation, settlement or provider terminal has ended this feed. */
    private fun feedOpen() = !cancelled.get() && !claim.released && providerTerminal.get() == null

    /** Releases the active-stream lease exactly once, even before a chunk has been acquired. */
    private fun settle(
        requeue: Boolean,
        coalesceFollowingAudio: Boolean = false,
        onSettled: () -> Unit = {},
    ): Boolean {
        val held = claim.release() ?: return false
        val owned = held.request?.chunk
        val live = held.live
        val changed =
            when {
                owned != null && requeue && coalesceFollowingAudio -> buffer.retryWithFollowingAudio(owned.chunkId)
                owned != null && requeue -> buffer.retry(owned.chunkId)
                owned != null -> buffer.acknowledge(owned.chunkId)
                live != null -> buffer.releaseLiveFeed(live.chunkId, live.feedToken, requeue)
                else -> false
            }
        capture.streamSettled(this)
        onSettled()
        return changed
    }

    /** Closes the writer and notifies feeder observers once even when cancellation races with completion. */
    private fun closePipe() {
        runCatching(writeEnd::close)
        if (!feedClosed.compareAndSet(false, true)) return
        while (true) feedClosedCallbacks.poll()?.invoke() ?: return
    }

    /** Releases the provider-facing descriptor independently of writer and capture ownership. */
    fun closeProviderEnd() = runCatching(providerEnd::close)
}
