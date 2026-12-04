package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationContextEdgesTest {
    private val edges = ConversationDictationContextEdges(leadingMillis = 3_000, trailingMillis = 2_000)
    private val offlineService =
        ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")

    /** Older builds would transcribe the context as speech, so only the build that strips it gets any. */
    @Test
    fun onlyTheOfflineServiceBuildThatStripsContextReceivesIt() {
        assertNull(conversationDictationContextEdges(null))
        assertNull(conversationDictationContextEdges(ConversationDictationCallerAudioProvider(offlineService, 70L)))
        assertNull(
            conversationDictationContextEdges(
                ConversationDictationCallerAudioProvider(ComponentName("other.recognizer", "Service"), 99L),
            ),
        )
        assertEquals(
            ConversationDictationContextEdges(),
            conversationDictationContextEdges(ConversationDictationCallerAudioProvider(offlineService, 71L)),
        )
        assertEquals(96_000, ConversationDictationContextEdges().leadingBytes)
        assertEquals(64_000, ConversationDictationContextEdges().trailingBytes)
    }

    @Test
    fun intentDeclaresContextOnlyWhenFramed() {
        val plain = conversationDictationRecognitionIntent()
        assertTrue(plain.withConversationDictationContextEdges(null) === plain)
        val framed = plain.withConversationDictationContextEdges(edges)
        assertEquals(3_000, framed.getIntExtra(OFFLINE_SPEECH_TO_TEXT_EXTRA_LEADING_CONTEXT_MS, 0))
        assertEquals(2_000, framed.getIntExtra(OFFLINE_SPEECH_TO_TEXT_EXTRA_TRAILING_CONTEXT_MS, 0))
        assertFalse(plain.hasExtra(OFFLINE_SPEECH_TO_TEXT_EXTRA_TRAILING_CONTEXT_MS))
    }

    /** A cut mid-sentence is only settled if the next words already exist when the request leaves. */
    @Test
    fun boundaryWaitsForDeclaredTrailingContextUntilCaptureFinishes() {
        val buffer =
            ConversationDictationAudioChunkBuffer(sessionId = 1L, minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES)
        assertTrue(buffer.append(ByteArray(320_000) { 1 }, 320_000, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(320_000))
        assertTrue(buffer.append(ByteArray(40_000) { 2 }, 40_000, hasSpeech = true))
        assertNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.append(ByteArray(24_000) { 3 }, 24_000, hasSpeech = true))
        val request = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))

        val context = buffer.requests.edgeContext(request, edges)
        assertArrayEquals(ByteArray(96_000), context.leading)
        assertArrayEquals(ByteArray(40_000) { 2 } + ByteArray(24_000) { 3 }, context.trailing)
    }

    @Test
    fun finishedCaptureReleasesTheBoundaryWithSilentTrailingContext() {
        val buffer =
            ConversationDictationAudioChunkBuffer(sessionId = 1L, minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES)
        assertTrue(buffer.append(ByteArray(320_000) { 1 }, 320_000, hasSpeech = true))
        assertNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.finish()
        val request = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(64_000), buffer.requests.edgeContext(request, edges).trailing)
    }

    /** Leading context is the end of the recognized span the request continues, never the request itself. */
    @Test
    fun leadingContextComesOnlyFromTheContiguousRecognizedSpan() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        val first = ByteArray(320_000) { (it / 1_000).toByte() }
        val second = ByteArray(320_000) { 7 }
        val third = ByteArray(80_000) { 9 }
        assertTrue(buffer.append(first, first.size, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(320_000))
        assertTrue(buffer.append(second, second.size, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(320_000))
        assertTrue(buffer.append(third, third.size, hasSpeech = true))

        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        val openingContext = buffer.requests.edgeContext(opening, edges)
        assertArrayEquals(ByteArray(96_000), openingContext.leading)
        assertArrayEquals(second.copyOf(64_000), openingContext.trailing)
        assertNotNull(buffer.requests.acknowledge(opening, "We decided to take the."))

        val next = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        val nextContext = buffer.requests.edgeContext(next, edges)
        assertArrayEquals(first.copyOfRange(first.size - 96_000, first.size), nextContext.leading)
        assertArrayEquals(third.copyOf(64_000), nextContext.trailing)
        assertArrayEquals("context is a copy; the queued audio stays intact", second, next.chunk.pcm)

        // Without its acknowledgment the next request does not continue a recognized span.
        assertTrue(buffer.acknowledge(next.chunk.chunkId))
        buffer.finish()
        val last = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(96_000), buffer.requests.edgeContext(last, edges).leading)
    }

    /** The feeder frames the request exactly as declared, and full feed counts the context bytes. */
    @Test
    fun feederWritesLeadingContextRequestAndTrailingContext() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 3L)
        val writes = CopyOnWriteArrayList<ByteArray>()
        val capture = recordingCapture(buffer, writes)
        val first = ByteArray(320_000) { 4 }
        val second = ByteArray(320_000) { 5 }
        assertTrue(buffer.append(first, first.size, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(320_000))
        assertTrue(buffer.append(second, second.size, hasSpeech = true))
        val closed = CountDownLatch(1)
        capture.forceFinish(closed::countDown)
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        try {
            val opening = feed(capture)
            assertArrayEquals(ByteArray(96_000) + first + second.copyOf(64_000), writes.joined())
            assertTrue(opening.fullyFed())
            assertNotNull(opening.acknowledge("We decided to take the."))
            opening.closeProviderEnd()

            writes.clear()
            val closing = feed(capture)
            assertArrayEquals(first.copyOfRange(224_000, 320_000) + second + ByteArray(64_000), writes.joined())
            assertTrue(closing.fullyFed())
            assertNotNull(closing.acknowledge("final checklist."))
            assertFalse(capture.hasPending())
            closing.closeProviderEnd()
        } finally {
            capture.discard {}
        }
    }

    private fun feed(capture: ConversationDictationCallerAudio): ConversationDictationCallerAudioStream {
        val stream = checkNotNull(capture.openProviderStream({}, edges))
        val fed = CountDownLatch(1)
        stream.onFeedClosed(fed::countDown)
        assertTrue(stream.start())
        assertTrue(fed.await(2, TimeUnit.SECONDS))
        return stream
    }

    private fun List<ByteArray>.joined(): ByteArray = fold(ByteArray(0)) { all, next -> all + next }

    private fun recordingCapture(
        buffer: ConversationDictationAudioChunkBuffer,
        writes: CopyOnWriteArrayList<ByteArray>,
    ): ConversationDictationCallerAudio =
        ConversationDictationCallerAudio(
            device =
                object : ConversationDictationAudioCaptureDevice {
                    override val initialized = true
                    override val recording = true

                    override fun start() = Unit

                    override fun read(
                        target: ShortArray,
                        waitForSamples: Boolean,
                    ): Int = 0

                    override fun stop() = Unit

                    override fun release() = Unit
                },
            buffer = buffer,
            pipeWriter =
                ConversationDictationAudioPipeWriter { _, source, offset, length ->
                    writes += source.copyOfRange(offset, offset + length)
                    length
                },
        )
}
