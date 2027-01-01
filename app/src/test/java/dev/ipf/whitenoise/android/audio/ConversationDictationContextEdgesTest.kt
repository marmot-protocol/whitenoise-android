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
        assertTrue(buffer.append(ByteArray(320_000) { 1 }, 320_000, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(320_000))
        assertTrue(buffer.append(ByteArray(40_000) { 2 }, 40_000, hasSpeech = true))
        assertNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.append(ByteArray(24_000) { 3 }, 24_000, hasSpeech = true))
        val request = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))

        val context = checkNotNull(buffer.requests.edgeContext(request, edges))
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
        assertArrayEquals(ByteArray(64_000), checkNotNull(buffer.requests.edgeContext(request, edges)).trailing)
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
        val openingContext = checkNotNull(buffer.requests.edgeContext(opening, edges))
        assertArrayEquals(ByteArray(96_000), openingContext.leading)
        assertArrayEquals(second.copyOf(64_000), openingContext.trailing)
        assertNotNull(buffer.requests.acknowledge(opening, "We decided to take the."))

        val next = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        val nextContext = checkNotNull(buffer.requests.edgeContext(next, edges))
        assertArrayEquals(first.copyOfRange(first.size - 96_000, first.size), nextContext.leading)
        assertArrayEquals(third.copyOf(64_000), nextContext.trailing)
        assertArrayEquals("context is a copy; the queued audio stays intact", second, next.chunk.pcm)

        // Without its acknowledgment the next request does not continue a recognized span.
        assertTrue(buffer.acknowledge(next.chunk.chunkId))
        buffer.finish()
        val last = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertFalse(buffer.requests.canRetryWithContext(last, requireContiguous = true))
        assertTrue(buffer.requests.canRetryWithContext(last))
        assertArrayEquals(ByteArray(96_000), checkNotNull(buffer.requests.edgeContext(last, edges)).leading)
    }

    /** A replay starts where its span started, so it gets the leading context that span was recognized with. */
    @Test
    fun contextReplayKeepsTheLeadingContextOfTheReplayedSpan() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 2L)
        val first = ByteArray(320_000) { (it / 1_000).toByte() }
        val second = ByteArray(320_000) { 7 }
        val third = ByteArray(80_000) { 9 }
        for (part in listOf(first, second)) {
            assertTrue(buffer.append(part, part.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(320_000))
        }
        assertTrue(buffer.append(third, third.size, hasSpeech = true))
        buffer.finish()

        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.requests.edgeContext(opening, edges)
        assertNotNull(buffer.requests.acknowledge(opening, "We decided to take the"))
        val middle = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        val sentWithMiddle = checkNotNull(buffer.requests.edgeContext(middle, edges)).leading
        assertArrayEquals(first.copyOfRange(first.size - 96_000, first.size), sentWithMiddle)
        assertNotNull(buffer.requests.acknowledge(middle, "final checklist"))

        val closing = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.requests.edgeContext(closing, edges)
        assertTrue(buffer.requests.retryWithContext(closing))
        val replay = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertEquals(listOf(middle.chunk), replay.replayParts)
        assertArrayEquals(sentWithMiddle, checkNotNull(buffer.requests.edgeContext(replay, edges)).leading)
        assertNotNull(buffer.requests.acknowledge(replay, "final checklist today."))
        buffer.discard()
    }

    @Test
    fun anUnframedRetryCannotKeepLeadingAudioFromTheAbandonedAttempt() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        repeat(3) { index ->
            val part = ByteArray(320_000) { (index + 1).toByte() }
            assertTrue(buffer.append(part, part.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(part.size))
        }
        buffer.finish()
        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.requests.edgeContext(opening, edges)
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))

        val framed = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(96_000) { 1 }, checkNotNull(buffer.requests.edgeContext(framed, edges)).leading)
        assertTrue(buffer.retry(framed.chunk.chunkId))
        val plain = checkNotNull(buffer.requests.pollRequest())
        assertNotNull(buffer.requests.acknowledge(plain, "middle words"))

        val following = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.requests.retryWithContext(following))
        val replay = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertEquals(listOf(plain.chunk), replay.replayParts)
        assertArrayEquals(ByteArray(96_000), checkNotNull(buffer.requests.edgeContext(replay, edges)).leading)
        buffer.discard()
    }

    @Test
    fun aFramedAttemptDropsGapReplayScheduledByAnUnframedProvider() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        repeat(3) { index ->
            val part = ByteArray(320_000) { (index + 1).toByte() }
            assertTrue(buffer.append(part, part.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(part.size))
        }
        buffer.finish()
        val opening = checkNotNull(buffer.requests.pollRequest())
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        val skipped = checkNotNull(buffer.requests.pollRequest())
        assertTrue(buffer.acknowledge(skipped.chunk.chunkId))
        val next = checkNotNull(buffer.requests.pollRequest())
        assertTrue(buffer.requests.retryWithContext(next))

        val framed = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(framed.replayParts.isEmpty())
        assertArrayEquals(ByteArray(96_000), checkNotNull(buffer.requests.edgeContext(framed, edges)).leading)
        assertNotNull(buffer.requests.acknowledge(framed, "final words"))
        buffer.discard()
    }

    @Test
    fun aRetiredFeederCannotWriteContextForTheSameRequeuedChunk() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        repeat(3) { index ->
            val part = ByteArray(320_000) { (index + 1).toByte() }
            assertTrue(buffer.append(part, part.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(part.size))
        }
        buffer.finish()
        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        val retired = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.retry(retired.chunk.chunkId))
        val current = checkNotNull(buffer.requests.pollRequest())
        assertTrue(retired.chunk === current.chunk)
        assertNull(buffer.requests.edgeContext(retired, edges))
        assertNotNull(buffer.requests.acknowledge(current, "middle words"))

        val closing = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.requests.retryWithContext(closing))
        val replay = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(96_000), checkNotNull(buffer.requests.edgeContext(replay, edges)).leading)
        buffer.discard()
    }

    @Test
    fun anUnframedReplayDoesNotKeepTheOldSpansLeadingAudio() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        repeat(4) { index ->
            val part = ByteArray(320_000) { (index + 1).toByte() }
            assertTrue(buffer.append(part, part.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(part.size))
        }
        buffer.finish()
        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.requests.edgeContext(opening, edges)
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        val middle = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(96_000) { 1 }, checkNotNull(buffer.requests.edgeContext(middle, edges)).leading)
        assertNotNull(buffer.requests.acknowledge(middle, "middle words"))

        val next = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.requests.retryWithContext(next))
        val framed = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(96_000) { 1 }, checkNotNull(buffer.requests.edgeContext(framed, edges)).leading)
        assertTrue(buffer.retry(framed.chunk.chunkId))
        val plain = checkNotNull(buffer.requests.pollRequest())
        assertNotNull(buffer.requests.acknowledge(plain, "middle and next words"))

        val following = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.requests.retryWithContext(following))
        val replay = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(ByteArray(96_000), checkNotNull(buffer.requests.edgeContext(replay, edges)).leading)
        buffer.discard()
    }

    /** A standalone Retry keeps the unheard samples and edge padding without reattaching a rejected full replay. */
    @Test
    fun aRejectedReplayCannotReattachOnStandaloneRetry() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        val openingPcm = ByteArray(320_000) { 1 }
        val tailPcm = ByteArray(32_000) { 2 }
        assertTrue(buffer.append(openingPcm, openingPcm.size, hasSpeech = true))
        assertTrue(buffer.sealCurrentIfAtLeast(openingPcm.size))
        assertTrue(buffer.append(tailPcm, tailPcm.size, hasSpeech = true))
        buffer.finish()

        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        val tail = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.requests.retryWithContext(tail, requireContiguous = true))
        val replay = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertEquals(opening.chunk.chunkId, replay.replacedSpanId)
        assertTrue(buffer.retryWithFollowingAudio(replay.chunk.chunkId))

        val standalone = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertNull(standalone.replacedSpanId)
        assertArrayEquals(tailPcm, standalone.chunk.pcm)
        assertArrayEquals(ByteArray(96_000) { 1 }, checkNotNull(buffer.requests.edgeContext(standalone, edges)).leading)
        assertFalse(buffer.requests.retryWithContext(standalone, requireContiguous = true))
        assertTrue(buffer.retryWithFollowingAudio(standalone.chunk.chunkId))
        val next = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertNull(next.replacedSpanId)
        assertArrayEquals(tailPcm, next.chunk.pcm)
        assertNotNull(buffer.requests.acknowledge(next, "quiet word"))
        assertFalse(buffer.hasPending)
        buffer.discard()
    }

    @Test
    fun aShortCoalescingRemainderKeepsTheFullContiguousLeadingAudio() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        for (value in listOf<Byte>(1, 2)) {
            val part = ByteArray(320_000) { value }
            assertTrue(buffer.append(part, part.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(part.size))
        }
        val opening = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.requests.edgeContext(opening, edges)
        assertNotNull(buffer.requests.acknowledge(opening, "opening words"))
        val followingPcm = ByteArray(160_000) { 3 } + ByteArray(32_000) { 4 }
        assertTrue(buffer.append(followingPcm, followingPcm.size, hasSpeech = true))
        val rejected = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertTrue(buffer.retryWithFollowingAudio(rejected.chunk.chunkId))
        assertTrue(buffer.append(ByteArray(320_000) { 5 }, 320_000, hasSpeech = true))
        buffer.finish()

        val coalesced = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        buffer.requests.edgeContext(coalesced, edges)
        assertNotNull(buffer.requests.acknowledge(coalesced, "coalesced words"))
        val remainder = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertEquals(32_000, remainder.chunk.pcm.size)
        assertArrayEquals(ByteArray(96_000) { 3 }, checkNotNull(buffer.requests.edgeContext(remainder, edges)).leading)
        assertNotNull(buffer.requests.acknowledge(remainder, "short remainder"))
        val following = checkNotNull(buffer.requests.pollRequest(edges.trailingBytes))
        assertArrayEquals(
            ByteArray(64_000) { 3 } + ByteArray(32_000) { 4 },
            checkNotNull(buffer.requests.edgeContext(following, edges)).leading,
        )
        buffer.discard()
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

    private fun feed(capture: ConversationDictationCallerAudio): ConversationDictationCallerAudioStream {
        val stream = checkNotNull(capture.openProviderStream({}, edges))
        val fed = CountDownLatch(1)
        stream.onFeedClosed(fed::countDown)
        assertTrue(stream.start())
        fed.awaitSignal()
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
