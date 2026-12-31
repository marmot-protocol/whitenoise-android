package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Copying recorded audio can fail on a full heap. That may end a recording, but never the app or the audio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationLowMemoryTest {
    @Volatile private var heapFull = false
    private val refusals = AtomicInteger()
    private val memory = limitedTo(MAX_DICTATION_BUFFER_BYTES)

    /** Allocations fail while [heapFull] is set, and for the next [refusals] requests. */
    private fun limitedTo(sharedBytes: Int) =
        ConversationDictationAudioMemory(sharedBytes, freeHeap = { Long.MAX_VALUE }) { size ->
            if (heapFull || refusals.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw OutOfMemoryError()
            ByteArray(size)
        }

    /** The read that fills a segment copies it, on the thread that records. */
    @Test
    fun fullSegmentThatCannotBeCopiedEndsTheRecordingVisibly() =
        assertCaptureEndsWithItsAudio(
            ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 4, memory = memory),
        )

    /** A pause closes a chunk of any size, so the same copy can fail after every read. */
    @Test
    fun pauseThatCannotCloseItsChunkEndsTheRecordingVisibly() =
        assertCaptureEndsWithItsAudio(
            ConversationDictationAudioChunkBuffer(sessionId = 2L, chunkBytes = 64, memory = memory),
        )

    /** Records one read followed by a pause into [buffer] on a full heap. */
    private fun assertCaptureEndsWithItsAudio(buffer: ConversationDictationAudioChunkBuffer) {
        // Every look at the clock is a second later, so the pause after the first read is long enough.
        val clock = AtomicLong()
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val capture =
            ConversationDictationCallerAudio(
                device = Speaking(),
                buffer = buffer,
                minSentenceChunkBytes = 4,
                elapsedRealtime = { clock.addAndGet(1_000L) },
            )
        val stream = checkNotNull(capture.openProviderStream(failures::add, contextEdges = null))
        heapFull = true
        try {
            assertTrue(stream.start(waitForProvider = true))
            awaitCondition { capture.closed }
            assertEquals(listOf(ConversationDictationCallerAudioFailure.BufferFull), failures.toList())

            heapFull = false
            stream.cancel()
            assertEquals(Speaking.PCM, buffer.takeAll())
        } finally {
            capture.discard {}
        }
    }

    /** The audio of every chunk that still waits, in order. */
    private fun ConversationDictationAudioChunkBuffer.takeAll(): List<Byte> =
        generateSequence { requests.pollRequest() }
            .flatMap { request ->
                request.chunk.pcm
                    .toList()
                    .also { requests.acknowledge(request, "text") }
            }.toList()

    /** What the failed copy left out of the recording must be free for another recording. */
    @Test
    fun failedCopyReturnsTheMemoryItDidNotUse() {
        val memory = limitedTo(30 * PCM_BYTES_PER_SECOND)
        val recording = continuousBuffer(memory)
        val second = ByteArray(PCM_BYTES_PER_SECOND) { 1 }
        repeat(118) { assertTrue(recording.append(second, second.size, hasSpeech = true)) }
        heapFull = true
        val twoSeconds = ByteArray(2 * PCM_BYTES_PER_SECOND) { 1 }
        assertThrows(OutOfMemoryError::class.java) {
            recording.append(twoSeconds, twoSeconds.size, hasSpeech = true)
        }
        assertEquals("everything up to the full segment is stored", 119 * second.size, recording.bufferedBytes)

        heapFull = false
        val other = continuousBuffer(memory)
        // 29 of the 30 shared seconds are in use, so one more than the guaranteed 90 seconds fits.
        val accepted = (0 until 100).takeWhile { other.append(second, second.size, hasSpeech = true) }.count()
        assertEquals(91, accepted)
    }

    /** The thread that feeds the service copies too. The audio then goes to the next request instead. */
    @Test
    fun feederWithoutMemoryReturnsTheAudioForAnotherRequest() =
        withLiveFeed { feed ->
            assertTrue(feed.buffer.append(SPOKEN, SPOKEN.size, hasSpeech = true))
            heapFull = true
            feed.open()
            awaitCondition { feed.failures.isNotEmpty() }
            assertEquals(listOf(ConversationDictationCallerAudioFailure.PipeFailed), feed.failures.toList())

            heapFull = false
            val next = feed.open()
            feed.buffer.finish()
            awaitCondition { next.fullyFed() }
            assertEquals(SPOKEN.toList(), feed.receivedPcm())
        }

    /** The service waits for the end of the audio, which comes only with the copy of the last segment. */
    @Test
    fun finalSegmentIsClosedByTheSameRequestOnceMemoryReturns() =
        withLiveFeed { feed ->
            assertTrue(feed.buffer.append(SPOKEN, SPOKEN.size, hasSpeech = true))
            val stream = feed.open()
            awaitCondition { feed.receivedPcm().size == SPOKEN.size }
            // Refuses the copy when recording ends and the first repetition by the feeder.
            refusals.set(2)
            feed.buffer.finish()

            awaitCondition { stream.fullyFed() }
            assertEquals(SPOKEN.toList(), feed.receivedPcm())
            assertTrue("the request still owns its audio", stream.isFinalChunk())
            assertEquals(emptyList<ConversationDictationCallerAudioFailure>(), feed.failures.toList())
        }

    /** Neither the request that streamed the audio nor the one after it may wait for memory forever. */
    @Test
    fun finalSegmentThatNeverGetsMemoryFailsItsRequestsAndStays() =
        withLiveFeed { feed ->
            assertTrue(feed.buffer.append(SPOKEN, SPOKEN.size, hasSpeech = true))
            feed.open()
            awaitCondition { feed.receivedPcm().size == SPOKEN.size }
            heapFull = true
            feed.buffer.finish()
            awaitCondition { feed.failures.size == 1 }
            feed.open()
            awaitCondition { feed.failures.size == 2 }
            assertEquals(setOf(ConversationDictationCallerAudioFailure.PipeFailed), feed.failures.toSet())

            heapFull = false
            assertEquals(SPOKEN.toList(), feed.buffer.takeAll())
        }

    /** Runs [block] with a recording whose audio is streamed to the service while it is captured. */
    private fun withLiveFeed(block: (LiveFeed) -> Unit) {
        val feed = LiveFeed(memory)
        try {
            block(feed)
        } finally {
            feed.capture.discard {}
        }
    }

    /** A recording with small segments and everything the service received from it. */
    private class LiveFeed(
        memory: ConversationDictationAudioMemory,
    ) {
        private val received = ByteArrayOutputStream()
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 3L,
                chunkBytes = 32,
                requestBytes = 32,
                retainAnchor = false,
                memory = memory,
            )
        val capture =
            ConversationDictationCallerAudio(
                device = Silent(),
                buffer = buffer,
                pipeWriter = { _, source, offset, length ->
                    synchronized(received) { received.write(source, offset, length) }
                    length
                },
                continuousStreaming = true,
            )

        /** Starts one request for the service. */
        fun open(): ConversationDictationCallerAudioStream =
            checkNotNull(capture.openProviderStream(failures::add, contextEdges = null)).also { assertTrue(it.start()) }

        /** Everything the service got so far, over all requests. */
        fun receivedPcm(): List<Byte> = synchronized(received) { received.toByteArray() }.toList()
    }

    /** Joining a rejected chunk with the audio after it is optional; the chunk itself must go back. */
    @Test
    fun retryWithoutMemoryKeepsBothPieces() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 8, memory = memory)
        val spoken = ByteArray(8) { (it + 1).toByte() }
        assertTrue(buffer.append(spoken, 4, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(4))
        val rejected = checkNotNull(buffer.poll())
        assertTrue(buffer.append(spoken.copyOfRange(4, 8), 4, hasSpeech = true))
        heapFull = true

        assertTrue(buffer.retryWithFollowingAudio(rejected.chunkId))

        heapFull = false
        buffer.finish()
        assertEquals(spoken.toList(), buffer.takeAll())
    }

    /** The continuous mode with the real segment sizes. */
    private fun continuousBuffer(memory: ConversationDictationAudioMemory) =
        ConversationDictationAudioChunkBuffer(
            sessionId = 5L,
            chunkBytes = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND,
            requestBytes = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND,
            minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
            retainAnchor = false,
            memory = memory,
        )

    /** Delivers two loud samples at a time. */
    private class Speaking : Silent() {
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            target.fill(0x4000, 0, 2)
            return 2
        }

        companion object {
            /** One read as it is stored. */
            val PCM = listOf<Byte>(0, 0x40, 0, 0x40)
        }
    }

    /** A microphone that is open and has nothing to deliver. */
    private open class Silent : ConversationDictationAudioCaptureDevice {
        @Volatile override var recording = true
        override val initialized = true

        override fun start() = Unit

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            while (recording) Thread.sleep(1L)
            return 0
        }

        override fun stop() {
            recording = false
        }

        override fun release() = Unit
    }

    private companion object {
        /** Four samples, each byte different, so a lost or repeated one shows. */
        val SPOKEN = ByteArray(8) { (it + 1).toByte() }
    }
}
