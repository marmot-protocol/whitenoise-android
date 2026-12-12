package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.pm.ServiceInfo
import android.os.Bundle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationContextEdgesTest {
    private val edges = ConversationDictationContextEdges(leadingMillis = 3_000, trailingMillis = 2_000)
    private val offlineService =
        ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")

    /** A build without the capability would transcribe the context as speech, so only a declaring one gets any. */
    @Test
    fun onlyTheOfflineServiceThatDeclaresTheCapabilityReceivesContext() {
        assertNull(conversationDictationContextEdges(null) { 1 })
        assertNull(conversationDictationContextEdges(offlineService) { 0 })
        var asked = false
        assertNull(
            conversationDictationContextEdges(ComponentName("other.recognizer", "Service")) {
                asked = true
                1
            },
        )
        assertFalse("another provider's meta-data is never read", asked)
        assertEquals(ConversationDictationContextEdges(), conversationDictationContextEdges(offlineService) { 1 })
        assertEquals(96_000, ConversationDictationContextEdges().leadingBytes)
        assertEquals(64_000, ConversationDictationContextEdges().trailingBytes)
    }

    @Test
    fun packageManagerReadsTheDeclaredIntegerCapability() {
        val packages = RuntimeEnvironment.getApplication().packageManager
        val service =
            ServiceInfo().apply {
                packageName = offlineService.packageName
                name = offlineService.className
            }
        assertNull(packages.callerAudioContextEdges(offlineService))
        shadowOf(packages).addOrUpdateService(service)
        assertNull(packages.callerAudioContextEdges(offlineService))
        service.metaData = Bundle().apply { putBoolean(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_CONTEXT_EDGES, true) }
        shadowOf(packages).addOrUpdateService(service)
        assertNull(packages.callerAudioContextEdges(offlineService))
        service.metaData = Bundle().apply { putInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_CONTEXT_EDGES, 1) }
        shadowOf(packages).addOrUpdateService(service)
        assertEquals(ConversationDictationContextEdges(), packages.callerAudioContextEdges(offlineService))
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
        buffer.appendAndSeal(ByteArray(320_000) { 1 })
        buffer.appendSpeech(ByteArray(40_000) { 2 })
        assertNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.appendSpeech(ByteArray(24_000) { 3 })
        val request = buffer.pollFramed()

        val context = checkNotNull(buffer.requests.edgeContext(request, edges))
        assertArrayEquals(ByteArray(96_000), context.leading)
        assertArrayEquals(ByteArray(40_000) { 2 } + ByteArray(24_000) { 3 }, context.trailing)
    }

    @Test
    fun finishedCaptureReleasesTheBoundaryWithSilentTrailingContext() {
        val buffer =
            ConversationDictationAudioChunkBuffer(sessionId = 1L, minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES)
        buffer.appendSpeech(ByteArray(320_000) { 1 })
        assertNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.finish()
        assertArrayEquals(ByteArray(64_000), buffer.edgeContext(buffer.pollFramed()).trailing)
    }

    /** Leading context is the end of the recognized span the request continues, never the request itself. */
    @Test
    fun leadingContextComesOnlyFromTheContiguousRecognizedSpan() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        val first = ByteArray(320_000) { (it / 1_000).toByte() }
        val second = ByteArray(320_000) { 7 }
        val third = ByteArray(80_000) { 9 }
        buffer.appendAndSeal(first)
        buffer.appendAndSeal(second)
        buffer.appendSpeech(third)

        val opening = buffer.pollFramed()
        val openingContext = buffer.edgeContext(opening)
        assertArrayEquals(ByteArray(96_000), openingContext.leading)
        assertArrayEquals(second.copyOf(64_000), openingContext.trailing)
        assertNotNull(buffer.requests.acknowledge(opening, "We decided to take the."))

        val next = buffer.pollFramed()
        val nextContext = buffer.edgeContext(next)
        assertArrayEquals(first.copyOfRange(first.size - 96_000, first.size), nextContext.leading)
        assertArrayEquals(third.copyOf(64_000), nextContext.trailing)
        assertArrayEquals("context is a copy; the queued audio stays intact", second, next.chunk.pcm)

        assertTrue(buffer.acknowledge(next.chunk.chunkId))
        buffer.finish()
        val last = buffer.pollFramed()
        assertFalse(buffer.requests.canRetryWithContext(last, requireContiguous = true))
        assertTrue(buffer.requests.canRetryWithContext(last))
        assertArrayEquals(ByteArray(96_000), buffer.edgeContext(last).leading)
    }

    /** A replay starts where its span started, so it gets the leading context that span was recognized with. */
    @Test
    fun contextReplayKeepsTheLeadingContextOfTheReplayedSpan() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 2L)
        val first = ByteArray(320_000) { (it / 1_000).toByte() }
        val second = ByteArray(320_000) { 7 }
        val third = ByteArray(80_000) { 9 }
        buffer.appendAndSeal(first)
        buffer.appendAndSeal(second)
        buffer.appendSpeech(third)
        buffer.finish()

        val opening = buffer.pollFramed()
        buffer.edgeContext(opening)
        assertNotNull(buffer.requests.acknowledge(opening, "We decided to take the"))
        val middle = buffer.pollFramed()
        val sentWithMiddle = buffer.edgeContext(middle).leading
        assertArrayEquals(first.copyOfRange(first.size - 96_000, first.size), sentWithMiddle)
        assertNotNull(buffer.requests.acknowledge(middle, "final checklist"))

        val closing = buffer.pollFramed()
        buffer.edgeContext(closing)
        assertTrue(buffer.requests.retryWithContext(closing))
        val replay = buffer.pollFramed()
        assertEquals(listOf(middle.chunk), replay.replayParts)
        assertArrayEquals(sentWithMiddle, buffer.edgeContext(replay).leading)
        assertNotNull(buffer.requests.acknowledge(replay, "final checklist today."))
        buffer.discard()
    }

    @Test
    fun anUnframedRetryCannotKeepLeadingAudioFromTheAbandonedAttempt() {
        val buffer = sealedSegmentsBuffer(3)
        val opening = buffer.pollFramed()
        buffer.edgeContext(opening)
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))

        val framed = buffer.pollFramed()
        assertArrayEquals(ByteArray(96_000) { 1 }, buffer.edgeContext(framed).leading)
        assertTrue(buffer.retry(framed.chunk.chunkId))
        val plain = checkNotNull(buffer.requests.pollRequest())
        assertNotNull(buffer.requests.acknowledge(plain, "middle words"))

        assertTrue(buffer.requests.retryWithContext(buffer.pollFramed()))
        val replay = buffer.pollFramed()
        assertEquals(listOf(plain.chunk), replay.replayParts)
        assertArrayEquals(ByteArray(96_000), buffer.edgeContext(replay).leading)
        buffer.discard()
    }

    @Test
    fun aFramedAttemptDropsGapReplayScheduledByAnUnframedProvider() {
        val buffer = sealedSegmentsBuffer(3)
        assertNotNull(buffer.requests.acknowledge(checkNotNull(buffer.requests.pollRequest()), "opening words"))
        assertTrue(buffer.acknowledge(checkNotNull(buffer.requests.pollRequest()).chunk.chunkId))
        assertTrue(buffer.requests.retryWithContext(checkNotNull(buffer.requests.pollRequest())))

        val framed = buffer.pollFramed()
        assertTrue(framed.replayParts.isEmpty())
        assertArrayEquals(ByteArray(96_000), buffer.edgeContext(framed).leading)
        assertNotNull(buffer.requests.acknowledge(framed, "final words"))
        buffer.discard()
    }

    @Test
    fun aRetiredFeederCannotWriteContextForTheSameRequeuedChunk() {
        val buffer = sealedSegmentsBuffer(3)
        assertNotNull(buffer.requests.acknowledge(buffer.pollFramed(), "opening words"))
        val retired = buffer.pollFramed()
        assertTrue(buffer.retry(retired.chunk.chunkId))
        val current = checkNotNull(buffer.requests.pollRequest())
        assertTrue(retired.chunk === current.chunk)
        assertNull(buffer.requests.edgeContext(retired, edges))
        assertNotNull(buffer.requests.acknowledge(current, "middle words"))

        assertTrue(buffer.requests.retryWithContext(buffer.pollFramed()))
        assertArrayEquals(ByteArray(96_000), buffer.edgeContext(buffer.pollFramed()).leading)
        buffer.discard()
    }

    @Test
    fun anUnframedReplayDoesNotKeepTheOldSpansLeadingAudio() {
        val buffer = sealedSegmentsBuffer(4)
        val opening = buffer.pollFramed()
        buffer.edgeContext(opening)
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        val middle = buffer.pollFramed()
        assertArrayEquals(ByteArray(96_000) { 1 }, buffer.edgeContext(middle).leading)
        assertNotNull(buffer.requests.acknowledge(middle, "middle words"))

        assertTrue(buffer.requests.retryWithContext(buffer.pollFramed()))
        val framed = buffer.pollFramed()
        assertArrayEquals(ByteArray(96_000) { 1 }, buffer.edgeContext(framed).leading)
        assertTrue(buffer.retry(framed.chunk.chunkId))
        val plain = checkNotNull(buffer.requests.pollRequest())
        assertNotNull(buffer.requests.acknowledge(plain, "middle and next words"))

        assertTrue(buffer.requests.retryWithContext(buffer.pollFramed()))
        assertArrayEquals(ByteArray(96_000), buffer.edgeContext(buffer.pollFramed()).leading)
        buffer.discard()
    }

    @Test
    fun aShortCoalescingRemainderKeepsTheFullContiguousLeadingAudio() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        listOf<Byte>(1, 2).forEach { value -> buffer.appendAndSeal(ByteArray(320_000) { value }) }
        val opening = buffer.pollFramed()
        buffer.edgeContext(opening)
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        buffer.appendSpeech(ByteArray(160_000) { 3 } + ByteArray(32_000) { 4 })
        assertTrue(buffer.retryWithFollowingAudio(buffer.pollFramed().chunk.chunkId))
        buffer.appendSpeech(ByteArray(320_000) { 5 })
        buffer.finish()

        val coalesced = buffer.pollFramed()
        buffer.edgeContext(coalesced)
        assertNotNull(buffer.requests.acknowledge(coalesced, "coalesced words"))
        val remainder = buffer.pollFramed()
        assertEquals(32_000, remainder.chunk.pcm.size)
        assertArrayEquals(ByteArray(96_000) { 3 }, buffer.edgeContext(remainder).leading)
        assertNotNull(buffer.requests.acknowledge(remainder, "short remainder"))
        assertArrayEquals(
            ByteArray(64_000) { 3 } + ByteArray(32_000) { 4 },
            buffer.edgeContext(buffer.pollFramed()).leading,
        )
        buffer.discard()
    }

    /** The feeder frames the request exactly as declared, and full feed counts the context bytes. */
    @Test
    fun feederWritesLeadingContextRequestAndTrailingContext() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 3L)
        val writes = CopyOnWriteArrayList<ByteArray>()
        val capture =
            ConversationDictationCallerAudio(
                device = StubAudioCaptureDevice(),
                buffer = buffer,
                pipeWriter = { _, source, offset, length ->
                    writes += source.copyOfRange(offset, offset + length)
                    length
                },
            )
        val first = ByteArray(320_000) { 4 }
        val second = ByteArray(320_000) { 5 }
        buffer.appendAndSeal(first)
        buffer.appendSpeech(second)
        val closed = CountDownLatch(1)
        capture.forceFinish(closed::countDown)
        closed.awaitSignal()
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

    private fun sealedSegmentsBuffer(count: Int): ConversationDictationAudioChunkBuffer =
        ConversationDictationAudioChunkBuffer(sessionId = 1L).apply {
            repeat(count) { index -> appendAndSeal(ByteArray(320_000) { (index + 1).toByte() }) }
            finish()
        }

    private fun ConversationDictationAudioChunkBuffer.pollFramed(): ConversationDictationAudioRequest {
        val request = requests.pollRequest(edges.trailingBytes)
        return checkNotNull(request)
    }

    private fun ConversationDictationAudioChunkBuffer.edgeContext(request: ConversationDictationAudioRequest) =
        checkNotNull(requests.edgeContext(request, edges))

    private fun feed(capture: ConversationDictationCallerAudio): ConversationDictationCallerAudioStream {
        val (stream, fed) = capture.openStartedStream(contextEdges = edges)
        fed.awaitSignal()
        return stream
    }

    private fun List<ByteArray>.joined(): ByteArray = fold(ByteArray(0)) { all, next -> all + next }
}
