package dev.ipf.whitenoise.android.audio

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val PIPE_RETRY_MILLIS = 10L
private const val REQUEST_POLL_MILLIS = 50L
private const val NO_CHUNK_ID = -1L

/** Twice the usual size of a Linux pipe, which is about four seconds of audio. */
private const val PIPE_CAPACITY_BYTES = 128L * 1024

/** A provider may load its speech model before it reads on, so its pipe gets as long as a slow start. */
private const val PIPE_STALL_TIMEOUT_MILLIS = CALLER_AUDIO_START_TIMEOUT_MILLIS

/** Holds the provider's read descriptor and the caller's nonblocking write descriptor. */
internal class ConversationDictationAudioPipe private constructor(
    val providerEnd: ParcelFileDescriptor,
    val writeEnd: ParcelFileDescriptor,
) {
    fun close() {
        runCatching(writeEnd::close)
        runCatching(providerEnd::close)
    }

    companion object {
        fun open(): ConversationDictationAudioPipe? =
            runCatching {
                val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
                val pipe = ConversationDictationAudioPipe(readEnd, writeEnd)
                runCatching {
                    // A blocked writer must be able to detect a stalled provider.
                    val descriptor = writeEnd.fileDescriptor
                    val flags = Os.fcntlInt(descriptor, OsConstants.F_GETFL, 0)
                    Os.fcntlInt(descriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                }.onFailure { pipe.close() }.getOrThrow()
                pipe
            }.onFailure {
                conversationDictationDiagnostic("event=caller_audio_pipe_failed type=${it.javaClass.simpleName}")
            }.getOrNull()
    }
}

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
) {
    private val writeEnd = pipe.writeEnd
    val providerEnd = pipe.providerEnd

    private val feeding = AtomicBoolean(false)
    private val settled = AtomicBoolean(false)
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
    private val chunk = AtomicReference<ConversationDictationAudioChunk?>(null)
    private val request = AtomicReference<ConversationDictationAudioRequest?>(null)
    private val claimLock = Any()
    private var liveChunkId = NO_CHUNK_ID
    private var liveFeedToken = NO_CHUNK_ID

    private data class FailureIdentity(
        val chunkId: Long,
        val version: String,
    )

    private val failureIdentity = AtomicReference<FailureIdentity?>(null)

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
        if (providerTerminal.compareAndSet(null, terminal)) {
            buffer.wakeFeeders()
            onFeedClosed(callback)
        }
    }

    /** Releases this generation’s chunk after a final transcript makes its audio expendable. */
    fun acknowledge(): Boolean = settle(requeue = false)

    /** An accepted result covers the entire feed and settles its transcript-span provenance once. */
    fun acknowledge(transcript: String): ConversationDictationAudioSettlement? {
        if (!fullyFed.get() || !settled.compareAndSet(false, true)) return null
        val owned = request.getAndSet(null)
        return if (owned == null) {
            null
        } else {
            chunk.set(null)
            val accepted = buffer.requests.acknowledge(owned, transcript)
            if (accepted == null) buffer.retry(owned.chunk.chunkId)
            capture.streamSettled(this)
            accepted
        }
    }

    fun request(): ConversationDictationAudioRequest? = request.get()

    /** A failed feeder retains only retry identity after relinquishing its PCM request. */
    fun requestVersion(): String? = request.get()?.version ?: failureIdentity.get()?.version

    /** Returns capture-side speech evidence for this generation's exact chunk, when claimed. */
    fun containsSpeech(): Boolean? = chunk.get()?.hasSpeech

    /** True only after every byte of this generation's exact chunk was supplied successfully. */
    fun fullyFed(): Boolean = fullyFed.get()

    /** The pipe itself holds the first bytes, so only more than that proves that somebody reads. */
    fun providerReads(): Boolean = writtenBytes.get() > PIPE_CAPACITY_BYTES

    /** Returns the stable identity of this generation's exact claimed chunk. */
    fun chunkId(): Long? = chunk.get()?.chunkId ?: failureIdentity.get()?.chunkId

    /** Checks sealed final ownership without acknowledging or changing retained PCM. */
    fun isFinalChunk(): Boolean = chunk.get()?.let { buffer.isFinalChunk(it.chunkId) } == true

    /** Returns this generation’s chunk to the front of the queue without duplicating its byte accounting. */
    fun retry(): Boolean = settle(requeue = true)

    /** Extends a no-speech chunk with following audio before returning it to the queue. */
    fun retryWithFollowingAudio(): Boolean = settle(requeue = true, coalesceFollowingAudio = true)

    /** Requeues the rejected new input with its immediately preceding recognized PCM. */
    fun retryWithContext(): Boolean {
        val owned = request.get()
        val requireContiguous = contextEdges != null
        return if (owned == null ||
            !buffer.requests.canRetryWithContext(owned, requireContiguous) ||
            !settled.compareAndSet(false, true)
        ) {
            false
        } else {
            val requeued = buffer.requests.retryWithContext(owned, requireContiguous)
            request.set(null)
            chunk.set(null)
            capture.streamSettled(this)
            requeued
        }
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

    /** Claims the next complete request and records it at once, so that a full heap cannot separate the two. */
    private fun claimRequest(): ConversationDictationAudioRequest? {
        if (!providerReady.get()) return null
        return buffer.requests.pollRequest(contextEdges?.trailingBytes ?: 0)?.also {
            request.set(it)
            chunk.set(it.chunk)
        }
    }

    private fun claimLiveFeed(): ConversationDictationLiveFeedHandle? {
        val handle = buffer.claimLiveFeed() ?: return null
        val kept =
            synchronized(claimLock) {
                if (cancelled.get() || settled.get() || providerTerminal.get() != null) {
                    false
                } else {
                    liveChunkId = handle.chunkId
                    liveFeedToken = handle.feedToken
                    true
                }
            }
        if (!kept) buffer.releaseLiveFeed(handle.chunkId, handle.feedToken, requeue = true)
        return handle.takeIf { kept }
    }

    private fun promoteSealedLive(
        sealed: ConversationDictationAudioRequest,
        feedToken: Long,
    ): Boolean {
        val promoted =
            synchronized(claimLock) {
                if (settled.get()) {
                    false
                } else {
                    request.set(sealed)
                    chunk.set(sealed.chunk)
                    liveChunkId = NO_CHUNK_ID
                    liveFeedToken = NO_CHUNK_ID
                    true
                }
            }
        if (promoted) buffer.adoptSealedLiveFeed(sealed.chunk.chunkId, feedToken)
        return promoted
    }

    private fun canClaimLiveFeed(): Boolean = providerReady.get() && continuousStreaming && contextEdges == null

    /** Waits for audio. A complete request is then in [request], and a segment that still records is returned. */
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
            val owned = request.get()
            when {
                liveHandle != null -> writeLiveFeed(liveHandle)
                owned == null -> logUnclaimedProviderResult()
                else -> writeClaimedChunk(owned)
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

    private fun writeClaimedChunk(owned: ConversationDictationAudioRequest) {
        if (cancelled.get() || settled.get()) {
            if (chunk.compareAndSet(owned.chunk, null)) buffer.retry(owned.chunk.chunkId)
        } else {
            writeChunk(owned)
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
                    if (failure.errno != OsConstants.EAGAIN) throw failure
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
        val activeRequest = request.get()
        val activeLiveId = synchronized(claimLock) { liveChunkId }
        if (activeRequest != null) {
            failureIdentity.set(FailureIdentity(activeRequest.chunk.chunkId, activeRequest.version))
        } else if (activeLiveId != NO_CHUNK_ID) {
            failureIdentity.set(FailureIdentity(activeLiveId, "$activeLiveId:live:0"))
        }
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

    /** Lets a genuine empty result reach the final-tail policy while capture is sealing. */
    private fun retainSilentTerminalClaim(): Boolean {
        val silentFinishingClaim = capture.isFinishing() && chunk.get()?.hasSpeech == false
        val active = !cancelled.get() && !settled.get()
        return providerTerminal.get() == ProviderTerminal.EmptyRecognition && silentFinishingClaim && active
    }

    /** True while no cancellation, settlement or provider terminal has ended this feed. */
    private fun feedOpen() = !cancelled.get() && !settled.get() && providerTerminal.get() == null

    /** Releases the active-stream lease exactly once, even before a chunk has been acquired. */
    private fun settle(
        requeue: Boolean,
        coalesceFollowingAudio: Boolean = false,
        onSettled: () -> Unit = {},
    ): Boolean {
        val owned: ConversationDictationAudioChunk?
        val liveId: Long
        val feedToken: Long
        synchronized(claimLock) {
            if (!settled.compareAndSet(false, true)) return false
            owned = chunk.getAndSet(null)
            liveId = liveChunkId
            feedToken = liveFeedToken
            liveChunkId = NO_CHUNK_ID
            liveFeedToken = NO_CHUNK_ID
            request.set(null)
        }
        val changed =
            when {
                owned != null && requeue && coalesceFollowingAudio -> buffer.retryWithFollowingAudio(owned.chunkId)
                owned != null && requeue -> buffer.retry(owned.chunkId)
                owned != null -> buffer.acknowledge(owned.chunkId)
                liveId != NO_CHUNK_ID -> buffer.releaseLiveFeed(liveId, feedToken, requeue)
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
