package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.system.ErrnoException
import android.system.OsConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationContinuousStreamingTest {
    private val offlineService =
        ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")

    @Test
    fun packageManagerReadsContinuousCallerAudioCapabilityOnlyForOfflineService() {
        val packages = RuntimeEnvironment.getApplication().packageManager
        val service =
            ServiceInfo().apply {
                packageName = offlineService.packageName
                name = offlineService.className
            }
        assertFalse(packages.supportsContinuousCallerAudio(offlineService))
        shadowOf(packages).addOrUpdateService(service)
        assertFalse(packages.supportsContinuousCallerAudio(offlineService))

        service.metaData = Bundle().apply { putInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_MAX_SECONDS, 60) }
        shadowOf(packages).addOrUpdateService(service)
        assertFalse(packages.supportsContinuousCallerAudio(offlineService))

        service.metaData = Bundle().apply { putInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_MAX_SECONDS, 3_600) }
        shadowOf(packages).addOrUpdateService(service)
        assertTrue(packages.supportsContinuousCallerAudio(offlineService))

        var otherChecked = false
        assertFalse(
            conversationDictationSupportsContinuousCallerAudio(ComponentName("other.pkg", "Service")) {
                otherChecked = true
                3_600
            },
        )
        assertFalse(otherChecked)
    }

    /** Live streaming forwards PCM incrementally before capture seals, then cleanly completes on finish(). */
    @Test
    fun continuousLiveStreamFeedsIncrementallyBeforeSealAndReleasesBufferOnAcknowledge() {
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = 32,
                requestBytes = 32,
                maxBufferedBytes = 64,
                minimumTailBytes = 0,
                retainAnchor = false,
            )
        val firstSliceWritten = CountDownLatch(1)
        val received = ByteArrayOutputStream()
        val observedSlices = mutableListOf<ByteArray>()
        val capture =
            ConversationDictationCallerAudio(
                device = IdleCaptureDevice(),
                buffer = buffer,
                pipeWriter = { _, source, offset, length ->
                    synchronized(received) {
                        observedSlices += source
                        received.write(source, offset, length)
                    }
                    if (synchronized(received) { received.size() } >= 8) firstSliceWritten.countDown()
                    length
                },
                continuousStreaming = true,
            )
        val part1 = ByteArray(8) { (it + 1).toByte() }
        val part2 = ByteArray(8) { (it + 21).toByte() }
        assertTrue(buffer.append(part1, part1.size, hasSpeech = true))

        val feedClosed = CountDownLatch(1)
        val stream =
            checkNotNull(
                capture.openProviderStream(onFailure = {}, contextEdges = null, continuousStreaming = true),
            )
        stream.onFeedClosed { feedClosed.countDown() }
        assertTrue(stream.start(waitForProvider = false))

        // First slice must stream BEFORE capture seals or reaches chunk ceiling.
        assertTrue("live slice must stream before finish()", firstSliceWritten.await(3, TimeUnit.SECONDS))
        assertFalse(stream.fullyFed())

        assertTrue(buffer.append(part2, part2.size, hasSpeech = true))
        buffer.finish()
        assertTrue("live feed must close to EOF on finish()", feedClosed.await(3, TimeUnit.SECONDS))
        assertTrue(stream.fullyFed())
        assertArrayEquals(part1 + part2, synchronized(received) { received.toByteArray() })
        val slices = synchronized(received) { observedSlices.toList() }
        assertTrue(slices.isNotEmpty() && slices.all { slice -> slice.all { it == 0.toByte() } })

        val settlement = stream.acknowledge("live transcript")
        assertNotNull(settlement)
        assertEquals("live transcript", settlement?.transcript)
        assertEquals(0, buffer.bufferedBytes)
        assertFalse(buffer.hasPending)
        capture.discard()
    }

    /** A provider EPIPE mid-live-stream keeps 100% of captured PCM intact for the replacement recognizer. */
    @Test
    fun continuousLiveStreamPreservesAllCapturedAudioAcrossPipeDisconnectRetry() {
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 2L,
                chunkBytes = 32,
                requestBytes = 32,
                maxBufferedBytes = 64,
                minimumTailBytes = 0,
                retainAnchor = false,
            )
        val failNextWrite = AtomicBoolean(false)
        val firstWriteDone = CountDownLatch(1)
        val firstFailure = AtomicReference<ConversationDictationCallerAudioFailure?>(null)
        val firstFailureLatch = CountDownLatch(1)
        val replayBytes = ByteArrayOutputStream()
        val replaying = AtomicBoolean(false)
        val capture =
            ConversationDictationCallerAudio(
                device = IdleCaptureDevice(),
                buffer = buffer,
                pipeWriter = { _, source, offset, length ->
                    if (failNextWrite.get()) throw ErrnoException("write", OsConstants.EPIPE)
                    if (replaying.get()) {
                        synchronized(replayBytes) { replayBytes.write(source, offset, length) }
                    } else {
                        firstWriteDone.countDown()
                    }
                    length
                },
                continuousStreaming = true,
            )
        val part1 = ByteArray(8) { 11 }
        val part2 = ByteArray(8) { 22 }
        assertTrue(buffer.append(part1, part1.size, hasSpeech = true))

        val (stream1, stream1Closed) =
            openStartedLiveStream(capture) {
                firstFailure.set(it)
                firstFailureLatch.countDown()
            }
        assertTrue(firstWriteDone.await(3, TimeUnit.SECONDS))

        failNextWrite.set(true)
        assertTrue(buffer.append(part2, part2.size, hasSpeech = true))
        assertTrue(firstFailureLatch.await(3, TimeUnit.SECONDS))
        assertTrue(stream1Closed.await(3, TimeUnit.SECONDS))
        assertEquals(ConversationDictationCallerAudioFailure.PipeFailed, firstFailure.get())
        assertFalse(stream1.fullyFed())
        assertNotNull(stream1.chunkId())

        // Replacement recognizer must receive EVERY byte from offset 0 through EOF.
        failNextWrite.set(false)
        replaying.set(true)
        val (stream2, stream2Closed) = openStartedLiveStream(capture) {}
        buffer.finish()
        assertTrue(stream2Closed.await(3, TimeUnit.SECONDS))
        assertTrue(stream2.fullyFed())
        assertArrayEquals(part1 + part2, synchronized(replayBytes) { replayBytes.toByteArray() })
        assertNotNull(stream2.acknowledge("recovered transcript"))
        assertEquals(0, buffer.bufferedBytes)
        capture.discard()
    }

    private fun openStartedLiveStream(
        capture: ConversationDictationCallerAudio,
        onFailure: (ConversationDictationCallerAudioFailure) -> Unit,
    ): Pair<ConversationDictationCallerAudioStream, CountDownLatch> {
        val closed = CountDownLatch(1)
        val stream =
            checkNotNull(
                capture.openProviderStream(onFailure = onFailure, contextEdges = null, continuousStreaming = true),
            )
        stream.onFeedClosed { closed.countDown() }
        assertTrue(stream.start(waitForProvider = false))
        return stream to closed
    }

    /** Hitting the continuous segment ceiling rotates cleanly without losing audio or starving the buffer. */
    @Test
    fun continuousLiveStreamRotatesSegmentsAndReleasesAcknowledgedBudget() {
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 3L,
                chunkBytes = 16,
                requestBytes = 16,
                maxBufferedBytes = 24,
                minimumTailBytes = 0,
                retainAnchor = false,
            )
        val segment1Received = ByteArrayOutputStream()
        val segment2Received = ByteArrayOutputStream()
        val activeSink = AtomicReference(segment1Received)
        val capture =
            ConversationDictationCallerAudio(
                device = IdleCaptureDevice(),
                buffer = buffer,
                pipeWriter = { _, source, offset, length ->
                    synchronized(activeSink.get()) { activeSink.get().write(source, offset, length) }
                    length
                },
                continuousStreaming = true,
            )
        val seg1PartA = ByteArray(8) { 1 }
        val seg1PartB = ByteArray(8) { 2 }
        val seg2PartA = ByteArray(8) { 3 }
        val seg2PartB = ByteArray(8) { 4 }

        assertTrue(buffer.append(seg1PartA, seg1PartA.size, hasSpeech = true))
        val stream1Closed = CountDownLatch(1)
        val stream1 =
            checkNotNull(
                capture.openProviderStream(onFailure = {}, contextEdges = null, continuousStreaming = true),
            )
        stream1.onFeedClosed { stream1Closed.countDown() }
        assertTrue(stream1.start(waitForProvider = false))

        // Filling chunkBytes seals Segment 1 into inFlight while Segment 2 starts capturing into headroom.
        assertTrue(buffer.append(seg1PartB, seg1PartB.size, hasSpeech = true))
        assertTrue(buffer.append(seg2PartA, seg2PartA.size, hasSpeech = true))
        assertTrue(stream1Closed.await(3, TimeUnit.SECONDS))
        assertTrue(stream1.fullyFed())
        assertArrayEquals(seg1PartA + seg1PartB, synchronized(segment1Received) { segment1Received.toByteArray() })

        // Acknowledging Segment 1 frees all 16 bytes immediately (retainAnchor = false) so Segment 2 can grow.
        assertNotNull(stream1.acknowledge("segment one"))
        assertEquals(8, buffer.bufferedBytes)
        assertTrue(buffer.append(seg2PartB, seg2PartB.size, hasSpeech = true))

        activeSink.set(segment2Received)
        val stream2Closed = CountDownLatch(1)
        val stream2 =
            checkNotNull(
                capture.openProviderStream(onFailure = {}, contextEdges = null, continuousStreaming = true),
            )
        stream2.onFeedClosed { stream2Closed.countDown() }
        assertTrue(stream2.start(waitForProvider = false))
        buffer.finish()
        assertTrue(stream2Closed.await(3, TimeUnit.SECONDS))
        assertTrue(stream2.fullyFed())
        assertArrayEquals(seg2PartA + seg2PartB, synchronized(segment2Received) { segment2Received.toByteArray() })
        assertNotNull(stream2.acknowledge("segment two"))
        assertEquals(0, buffer.bufferedBytes)
        capture.discard()
    }

    /** A 100 ms final read is too short to decode by itself, even though it can contain speech. */
    @Test
    fun finishDuringLiveRotationIncludesShortTailInOriginalRequest() {
        for (pause in listOf(true, false)) {
            val second = CALLER_AUDIO_MINIMUM_TAIL_BYTES
            val prefix = ByteArray((if (pause) 45 else 59) * second)
            val tail = ByteArray(second / 10) { 1 }
            val buffer = continuousBuffer()
            assertTrue(buffer.append(prefix, prefix.size, hasSpeech = false))
            val feed = checkNotNull(buffer.claimLiveFeed())
            if (pause) assertTrue(buffer.sealCurrentIfAtLeast(prefix.size))
            assertTrue(buffer.append(tail, tail.size, hasSpeech = true))
            val slice = buffer.readLiveSlice(feed.chunkId, feed.feedToken, 0, 1L) { true }
            assertTrue(slice is ConversationDictationLiveFeedSlice.Available)
            assertArrayEquals(prefix, (slice as ConversationDictationLiveFeedSlice.Available).pcm)

            buffer.finish()
            val end = buffer.readLiveSlice(feed.chunkId, feed.feedToken, slice.nextOffset, 1L) { true }
            assertTrue(end is ConversationDictationLiveFeedSlice.Sealed)
            val sealed = end as ConversationDictationLiveFeedSlice.Sealed
            assertArrayEquals(tail, sealed.remainingPcm)
            assertTrue(sealed.request.chunk.hasSpeech)
            assertArrayEquals(prefix + tail, sealed.request.chunk.pcm)
            assertNotNull(buffer.requests.acknowledge(sealed.request, "complete phrase"))
            assertFalse(buffer.hasPending)
            assertEquals(0, buffer.bufferedBytes)
        }
    }

    /** Crossing the hard boundary mid-read must leave a decodable, contiguous successor. */
    @Test
    fun rotationPreservesEverySampleAcrossTheLastReadAndRetry() {
        val second = CALLER_AUDIO_MINIMUM_TAIL_BYTES
        val pcm = ByteArray(60 * second + second / 10) { it.toByte() }
        val buffer = continuousBuffer()
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        val first = checkNotNull(buffer.requests.pollRequest())
        assertEquals(59 * second, first.chunk.pcm.size)
        assertArrayEquals(pcm.copyOf(59 * second), first.chunk.pcm)
        buffer.finish()
        assertTrue(buffer.retryWithFollowingAudio(first.chunk.chunkId))
        val extended = checkNotNull(buffer.requests.pollRequest())
        val boundary = pcm.size - second
        assertArrayEquals(pcm.copyOf(boundary), extended.chunk.pcm)
        assertNotNull(buffer.requests.acknowledge(extended, "first"))
        val secondRequest = checkNotNull(buffer.requests.pollRequest())
        assertEquals(extended.chunk.lastSampleExclusive, secondRequest.chunk.firstSample)
        assertTrue(buffer.retry(secondRequest.chunk.chunkId))
        val retry = checkNotNull(buffer.requests.pollRequest())
        assertArrayEquals(pcm.copyOfRange(boundary, pcm.size), retry.chunk.pcm)
        assertNotNull(buffer.requests.acknowledge(retry, "second"))
        assertEquals(0, buffer.bufferedBytes)
    }

    /** A rejected live segment can borrow only the contiguous samples before the next request's reserve. */
    @Test
    fun liveRetryExtendsBeforeFinishAndPreservesTheNextMicrophoneRead() {
        verifyLiveRetry(segmentSeconds = 45, followingSeconds = 3, retrySeconds = 47, voicedTail = true)
        verifyLiveRetry(segmentSeconds = 45, followingSeconds = 3, retrySeconds = 47, voicedTail = false)
        verifyLiveRetry(segmentSeconds = 59, followingSeconds = 3, retrySeconds = 60, voicedTail = true)
        verifyLiveRetry(segmentSeconds = 59, followingSeconds = 1, retrySeconds = 59, voicedTail = true)
    }

    private fun verifyLiveRetry(
        segmentSeconds: Int,
        followingSeconds: Int,
        retrySeconds: Int,
        voicedTail: Boolean,
    ) {
        val second = CALLER_AUDIO_MINIMUM_TAIL_BYTES
        val buffer = continuousBuffer()
        val segment = ByteArray(segmentSeconds * second) { 1 }
        val borrowed = ByteArray((retrySeconds - segmentSeconds) * second) { 2 }
        val reserve = ByteArray(followingSeconds * second - borrowed.size) { if (voicedTail) 3 else 0 }
        assertTrue(buffer.append(segment, segment.size, hasSpeech = true))
        val feed = checkNotNull(buffer.claimLiveFeed())
        if (segmentSeconds == 45) assertTrue(buffer.sealCurrentIfAtLeast(segment.size))
        assertTrue(buffer.append(borrowed, borrowed.size, hasSpeech = true))
        assertTrue(buffer.append(reserve, reserve.size, hasSpeech = voicedTail))
        val slice = buffer.readLiveSlice(feed.chunkId, feed.feedToken, 0, 1L) { true }
        val original = (slice as ConversationDictationLiveFeedSlice.Sealed).request
        buffer.adoptSealedLiveFeed(feed.chunkId, feed.feedToken)
        assertArrayEquals(segment, original.chunk.pcm)
        assertTrue(buffer.retryWithFollowingAudio(original.chunk.chunkId))
        val retry = checkNotNull(buffer.requests.pollRequest())
        assertEquals(original.chunk.chunkId, retry.chunk.chunkId)
        assertArrayEquals(segment + borrowed, retry.chunk.pcm)
        assertEquals(segment.size + borrowed.size + reserve.size, buffer.bufferedBytes)
        assertTrue(buffer.retryWithFollowingAudio(retry.chunk.chunkId))
        val replay = checkNotNull(buffer.requests.pollRequest())
        assertEquals(retry.version, replay.version)
        assertArrayEquals(retry.chunk.pcm, replay.chunk.pcm)
        assertNotNull(buffer.requests.acknowledge(replay, "first"))
        assertEquals(reserve.size, buffer.bufferedBytes)

        val lastRead = ByteArray(second / 10)
        assertTrue(buffer.append(lastRead, lastRead.size, hasSpeech = false))
        buffer.finish()
        val tail = checkNotNull(buffer.requests.pollRequest())
        assertEquals(replay.chunk.lastSampleExclusive, tail.chunk.firstSample)
        assertEquals(voicedTail, tail.chunk.hasSpeech)
        assertArrayEquals(reserve + lastRead, tail.chunk.pcm)
        assertTrue(buffer.acknowledge(tail.chunk.chunkId))
        assertEquals(0, buffer.bufferedBytes)
        assertFalse(buffer.hasPending)
    }

    private fun continuousBuffer() =
        ConversationDictationAudioChunkBuffer(
            sessionId = 5L,
            chunkBytes = 60 * CALLER_AUDIO_MINIMUM_TAIL_BYTES,
            requestBytes = 60 * CALLER_AUDIO_MINIMUM_TAIL_BYTES,
            minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
            retainAnchor = false,
        )

    /** A stale cancelled feeder sharing the same chunkId cannot steal its replacement's sealed request. */
    @Test
    fun cancelledLiveFeederCannotStealReplacementSealedRequest() {
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 4L,
                chunkBytes = 16,
                requestBytes = 16,
                maxBufferedBytes = 32,
                minimumTailBytes = 0,
                retainAnchor = false,
            )
        val pcm = ByteArray(8) { 7 }
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        val first = checkNotNull(buffer.claimLiveFeed())
        assertTrue(buffer.releaseLiveFeed(first.chunkId, first.feedToken, requeue = true))

        val replacement = checkNotNull(buffer.claimLiveFeed())
        assertEquals(first.chunkId, replacement.chunkId)
        assertTrue(first.feedToken != replacement.feedToken)
        buffer.finish()

        // Stale first feeder resuming after replacement sealed must see Cancelled and leave sealed request intact.
        val staleSlice = buffer.readLiveSlice(first.chunkId, first.feedToken, 0, 10L) { true }
        assertEquals(ConversationDictationLiveFeedSlice.Cancelled, staleSlice)
        assertFalse(buffer.releaseLiveFeed(first.chunkId, first.feedToken, requeue = true))

        val ownedSlice = buffer.readLiveSlice(replacement.chunkId, replacement.feedToken, 0, 10L) { true }
        val sealed = ownedSlice as ConversationDictationLiveFeedSlice.Sealed
        assertEquals(replacement.chunkId, sealed.request.chunk.chunkId)
        assertArrayEquals(pcm, sealed.remainingPcm)
        buffer.adoptSealedLiveFeed(sealed.request.chunk.chunkId, replacement.feedToken)
        buffer.discard()
    }

    /** Settlement after readLiveSlice returns Sealed but before stream adoption must requeue or acknowledge cleanly. */
    @Test
    fun sealedLiveFeedSettlementBeforeStreamAdoptionPreservesBothDispositions() {
        for (requeue in listOf(true, false)) {
            val buffer =
                ConversationDictationAudioChunkBuffer(
                    sessionId = 5L,
                    chunkBytes = 16,
                    requestBytes = 16,
                    maxBufferedBytes = 32,
                    minimumTailBytes = 0,
                    retainAnchor = false,
                )
            val pcm = ByteArray(8) { 9 }
            assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
            val handle = checkNotNull(buffer.claimLiveFeed())
            buffer.finish()

            val slice = buffer.readLiveSlice(handle.chunkId, handle.feedToken, 0, 10L) { true }
            val sealed = slice as ConversationDictationLiveFeedSlice.Sealed
            assertEquals(handle.chunkId, sealed.request.chunk.chunkId)

            // Stream settles BEFORE adoptSealedLiveFeed runs (simulating cancellation during ownership handoff).
            assertTrue(buffer.releaseLiveFeed(handle.chunkId, handle.feedToken, requeue = requeue))
            if (requeue) {
                val polled = checkNotNull(buffer.poll())
                assertEquals(handle.chunkId, polled.chunkId)
                assertArrayEquals(pcm, polled.pcm)
                assertEquals(pcm.size, buffer.bufferedBytes)
            } else {
                assertFalse(buffer.hasPending)
                assertEquals(0, buffer.bufferedBytes)
            }
            // A duplicate release after settlement is rejected cleanly.
            assertFalse(buffer.releaseLiveFeed(handle.chunkId, handle.feedToken, requeue = requeue))
            buffer.discard()
        }
    }

    @Test
    fun diagnosticSchemaAcceptsContinuousStreamingEvents() {
        val mode =
            checkNotNull(
                DictationDiagnosticSchema.parse(
                    "event=caller_audio_mode enabled=true continuous=true context_edges=false " +
                        "system_selected=false provider_records=false supported=true requirement=Supported",
                ),
            )
        assertEquals(0L, mode.filteredFields)
        assertEquals(true, mode.fields["continuous"])
        assertEquals(false, mode.fields["context_edges"])

        val started =
            checkNotNull(
                DictationDiagnosticSchema.parse(
                    "event=caller_audio_started sample_rate=16000 channels=1 encoding=pcm16 " +
                        "chunk_seconds=45-60 request_seconds=60 buffer_seconds=90",
                ),
            )
        assertEquals(0L, started.filteredFields)
        assertEquals("45-60", started.fields["chunk_seconds"])
    }

    private class IdleCaptureDevice : ConversationDictationAudioCaptureDevice {
        override val initialized: Boolean = true
        override var recording: Boolean = false
            private set

        override fun start() {
            recording = true
        }

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            while (recording && waitForSamples) {
                Thread.sleep(20L)
            }
            return 0
        }

        override fun stop() {
            recording = false
        }

        override fun release() {
            recording = false
        }
    }
}
