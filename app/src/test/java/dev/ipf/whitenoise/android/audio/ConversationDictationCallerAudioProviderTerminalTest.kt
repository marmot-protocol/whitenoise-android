package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A provider terminal callback ends an unfinished feed at once instead of waiting for the pipe stall. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCallerAudioProviderTerminalTest {
    /** An idle provider end before any chunk is claimed closes the feed and leaves later audio queued. */
    @Test
    fun terminalBeforeClaimClosesTheFeedAtOnce() {
        val releaseRead = CountDownLatch(1)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture =
            ConversationDictationCallerAudio(
                scriptedCaptureDevice(onRead = { _, _ ->
                    releaseRead.awaitSignal()
                    0
                }),
                buffer,
                ConversationDictationAudioPipeWriter { _, _, _, length -> length },
            ) { 0L }
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        try {
            assertTrue(stream.start())
            endFeedAndAwait(stream)
            assertTrue(failures.isEmpty())
            assertNull(stream.chunkId())
            assertNull(stream.requestVersion())
            assertFalse(stream.fullyFed())

            buffer.appendSpeech(TEST_CALLER_AUDIO_PCM)
            assertArrayEquals(TEST_CALLER_AUDIO_PCM, checkNotNull(buffer.poll()).pcm)
            assertTrue(failures.isEmpty())
        } finally {
            stream.closeAndDiscard(capture)
            releaseRead.countDown()
        }
    }

    /** A terminal callback mid-write requeues the exact chunk with its identity and reports a pipe failure first. */
    @Test
    fun terminalMidWriteRequeuesTheExactChunkWithoutAStall() {
        val writes = AtomicInteger(0)
        val stalled = CountDownLatch(1)
        val worker = AtomicReference<Thread>()
        val buffer = testPcmBuffer()
        val capture =
            sealedDictationCapture(
                buffer,
                ConversationDictationAudioPipeWriter { _, _, _, _ ->
                    worker.set(Thread.currentThread())
                    if (writes.incrementAndGet() == 1) {
                        2
                    } else {
                        stalled.countDown()
                        0
                    }
                },
            )
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        try {
            assertTrue(stream.start())
            stalled.awaitSignal()
            val failuresAtClose = endFeedAndAwait(stream, failures)
            val feeder = checkNotNull(worker.get())
            feeder.join(2_000L)
            assertFalse(feeder.isAlive)
            val pipeFailed = listOf(ConversationDictationCallerAudioFailure.PipeFailed)
            assertEquals(pipeFailed, failuresAtClose)
            assertEquals(pipeFailed, failures.toList())
            assertFalse(stream.fullyFed())
            assertNull(stream.request())
            assertEquals(1L, stream.chunkId())
            assertEquals("1:4:0", stream.requestVersion())
            assertArrayEquals(TEST_CALLER_AUDIO_PCM, checkNotNull(buffer.poll()).pcm)
        } finally {
            stream.closeAndDiscard(capture)
        }
    }

    /** A fully fed stream ignores the early-end path, so its accepted result still settles normally. */
    @Test
    fun fullyFedResultIsUnaffected() {
        val buffer = testPcmBuffer()
        val capture = sealedDictationCapture(buffer, ConversationDictationAudioPipeWriter { _, _, _, length -> length })
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val (stream, fed) = capture.openStartedStream(failures::add)
        try {
            fed.awaitSignal()
            assertTrue(stream.fullyFed())
            endFeedAndAwait(stream)
            assertTrue(stream.fullyFed())
            assertNotNull(stream.request())
            assertEquals(1L, stream.chunkId())
            assertNotNull(stream.acknowledge("hello"))
            assertFalse(buffer.hasPending)
            assertTrue(failures.isEmpty())
        } finally {
            stream.closeAndDiscard(capture)
        }
    }

    /** A terminal during the final write requeues the chunk and reports a pipe failure once that write returns. */
    @Test
    fun terminalDuringTheFinalWriteRequeuesTheChunk() = assertTerminalDuringFinalWriteRequeuesChunk(context = null)

    @Test
    fun terminalDuringTrailingContextCannotAcknowledgeTheRequest() {
        assertTerminalDuringFinalWriteRequeuesChunk(ConversationDictationContextEdges())
    }

    /** The actual Android callback must reach the controller with the exact silent claim still owned. */
    @Test
    fun emptyPlatformTerminalKeepsPartiallyFedSilentFinalChunkForCompletion() {
        listOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, null).forEach { terminal ->
            verifyEarlyPlatformTerminal(terminal, hasSpeech = false, expectedClaim = ClaimDisposition.SilentFinal)
        }
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.SilentFinal,
            writeFault = WriteFault(OsConstants.EPIPE),
        )
        verifyEarlyPlatformTerminal(null, hasSpeech = false, expectedClaim = ClaimDisposition.SilentFinal, result = " ")
    }

    @Test
    fun speechBearingAndNonemptyPlatformTerminalsStillRequeuePartialInput() {
        verifyEarlyPlatformTerminal(SpeechRecognizer.ERROR_NO_MATCH, hasSpeech = true, ClaimDisposition.Requeued)
        verifyEarlyPlatformTerminal(SpeechRecognizer.ERROR_CLIENT, hasSpeech = false, ClaimDisposition.Requeued)
        verifyEarlyPlatformTerminal(null, hasSpeech = false, ClaimDisposition.Requeued, result = "words")
    }

    @Test
    fun independentWriteFaultsAndSpeechBearingBrokenPipesStillRequeue() {
        listOf(
            Triple(SpeechRecognizer.ERROR_NO_MATCH, false, WriteFault(OsConstants.EPIPE, beforeTerminal = true)),
            Triple(SpeechRecognizer.ERROR_NO_MATCH, false, WriteFault(OsConstants.EIO)),
            Triple(SpeechRecognizer.ERROR_NO_MATCH, true, WriteFault(OsConstants.EPIPE)),
            Triple(SpeechRecognizer.ERROR_CLIENT, false, WriteFault(OsConstants.EPIPE)),
        ).forEach { (error, hasSpeech, fault) ->
            verifyEarlyPlatformTerminal(error, hasSpeech, ClaimDisposition.Requeued, writeFault = fault)
        }
    }

    @Test
    fun silentClaimWithFollowingSpeechCannotBeReleasedAsFinalTail() =
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.SilentWithFollowingSpeech,
        )

    private enum class ClaimDisposition {
        SilentFinal,
        SilentWithFollowingSpeech,
        Requeued,
    }

    private data class WriteFault(
        val errno: Int,
        val beforeTerminal: Boolean = false,
    )

    private fun verifyEarlyPlatformTerminal(
        error: Int?,
        hasSpeech: Boolean,
        expectedClaim: ClaimDisposition,
        writeFault: WriteFault? = null,
        result: String? = null,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val inWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val pcm = if (hasSpeech) TEST_CALLER_AUDIO_PCM else ByteArray(TEST_CALLER_AUDIO_PCM.size)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 4, maxBufferedBytes = 8)
        buffer.appendSpeech(pcm, hasSpeech)
        if (expectedClaim == ClaimDisposition.SilentWithFollowingSpeech) buffer.appendSpeech(TEST_CALLER_AUDIO_PCM)
        val capture =
            sealedDictationCapture(
                buffer,
                ConversationDictationAudioPipeWriter { _, _, offset, _ ->
                    if (offset == 0) {
                        2
                    } else {
                        inWrite.countDown()
                        releaseWrite.awaitSignal()
                        writeFault?.let { throw ErrnoException("write", it.errno) }
                        0
                    }
                },
            )
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        val terminals = mutableListOf<String?>()
        val session =
            AndroidConversationDictationPlatformSession(
                context,
                ComponentName(context.packageName, "TestRecognitionService"),
                stream,
                testRecognitionListener(onResult = { terminals += it }, onError = { terminals += it.name }),
                waitForProvider = false,
                providerIsCurrent = { true },
            )
        try {
            session.startWithCallerAudio()
            shadowOf(context.mainLooper).idle()
            inWrite.awaitSignal()
            if (writeFault?.beforeTerminal == true) {
                closeFeed(stream, releaseWrite)
                deliverPlatformTerminal(error, result)
            } else {
                deliverPlatformTerminal(error, result)
                closeFeed(stream, releaseWrite)
            }
            shadowOf(context.mainLooper).idle()
            assertEquals(listOf(error?.toConversationDictationFailure()?.name ?: result), terminals)
            assertTerminalClaim(session, buffer, pcm, failures, expectedClaim)
        } finally {
            releaseWrite.countDown()
            session.destroy()
            capture.discard {}
        }
    }

    private fun closeFeed(
        stream: ConversationDictationCallerAudioStream,
        releaseWrite: CountDownLatch,
    ) {
        val closed = CountDownLatch(1)
        stream.onFeedClosed(closed::countDown)
        releaseWrite.countDown()
        closed.awaitSignal()
    }

    private fun deliverPlatformTerminal(
        error: Int?,
        result: String?,
    ) {
        val recognizer = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
        if (error != null) {
            recognizer.triggerOnError(error)
        } else {
            recognizer.triggerOnResults(
                Bundle().apply {
                    result?.let { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(it)) }
                },
            )
        }
        val duplicate =
            if (error == SpeechRecognizer.ERROR_CLIENT || !result.isNullOrBlank()) {
                SpeechRecognizer.ERROR_NO_MATCH
            } else {
                SpeechRecognizer.ERROR_CLIENT
            }
        recognizer.triggerOnError(duplicate)
    }

    private fun assertTerminalClaim(
        session: AndroidConversationDictationPlatformSession,
        buffer: ConversationDictationAudioChunkBuffer,
        pcm: ByteArray,
        failures: List<ConversationDictationCallerAudioFailure>,
        expectedClaim: ClaimDisposition,
    ) {
        assertFalse(session.callerAudioFullyFed())
        assertNull(session.acknowledgeCallerAudio("partial"))
        if (expectedClaim == ClaimDisposition.Requeued) {
            assertEquals(listOf(ConversationDictationCallerAudioFailure.PipeFailed), failures)
            assertNull(session.callerAudioRequest())
            assertArrayEquals(pcm, checkNotNull(buffer.poll()).pcm)
        } else {
            assertTrue(failures.isEmpty())
            assertNotNull(session.callerAudioRequest())
            assertEquals(false, session.callerAudioContainsSpeech())
            if (expectedClaim == ClaimDisposition.SilentFinal) {
                assertTrue(session.callerAudioIsFinalChunk())
                assertTrue(session.acknowledgeCallerAudio())
                assertFalse(buffer.hasPending)
            } else {
                assertFalse(session.callerAudioIsFinalChunk())
                assertTrue(session.retryCallerAudio())
                val retried = checkNotNull(buffer.poll())
                assertArrayEquals(pcm, retried.pcm)
                assertTrue(buffer.acknowledge(retried.chunkId))
                assertArrayEquals(TEST_CALLER_AUDIO_PCM, checkNotNull(buffer.poll()).pcm)
            }
        }
    }

    private fun assertTerminalDuringFinalWriteRequeuesChunk(context: ConversationDictationContextEdges?) {
        val inWrite = CountDownLatch(1)
        val terminalSent = CountDownLatch(1)
        val buffer = testPcmBuffer()
        val capture =
            sealedDictationCapture(
                buffer,
                ConversationDictationAudioPipeWriter { _, _, _, length ->
                    if (context == null || length == context.trailingBytes) {
                        inWrite.countDown()
                        terminalSent.awaitSignal()
                    }
                    length
                },
            )
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add, context))
        try {
            assertTrue(stream.start())
            inWrite.awaitSignal()
            val failuresAtClose = endFeedAndAwait(stream, failures) { terminalSent.countDown() }
            val pipeFailed = listOf(ConversationDictationCallerAudioFailure.PipeFailed)
            assertEquals(pipeFailed, failuresAtClose)
            assertEquals(pipeFailed, failures.toList())
            assertFalse(stream.fullyFed())
            assertNull(stream.acknowledge("hello"))
            assertEquals(1L, stream.chunkId())
            assertEquals("1:4:0", stream.requestVersion())
            assertArrayEquals(TEST_CALLER_AUDIO_PCM, checkNotNull(buffer.poll()).pcm)
        } finally {
            stream.closeAndDiscard(capture)
        }
    }

    /** A terminal before the claimed chunk wrote any byte requeues it unidentified and reports no pipe failure. */
    @Test
    fun terminalBeforeAnyByteOfAClaimRequeuesWithoutFailure() {
        val inWrite = CountDownLatch(1)
        val terminalSent = CountDownLatch(1)
        val buffer = testPcmBuffer()
        val capture =
            sealedDictationCapture(
                buffer,
                ConversationDictationAudioPipeWriter { _, _, _, _ ->
                    inWrite.countDown()
                    terminalSent.awaitSignal()
                    0
                },
            )
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        try {
            assertTrue(stream.start())
            inWrite.awaitSignal()
            endFeedAndAwait(stream) { terminalSent.countDown() }
            assertEquals(emptyList<ConversationDictationCallerAudioFailure>(), failures.toList())
            assertFalse(stream.fullyFed())
            assertNull(stream.chunkId())
            assertArrayEquals(TEST_CALLER_AUDIO_PCM, checkNotNull(buffer.poll()).pcm)
        } finally {
            stream.closeAndDiscard(capture)
        }
    }

    /** A terminal callback racing the feeder's claim never closes the feed while the chunk is unaccounted for. */
    @Test
    fun terminalRacingAClaimLeavesTheChunkQueuedOrIdentified() {
        repeat(RACE_ATTEMPTS) {
            val buffer = testPcmBuffer()
            val capture = sealedDictationCapture(buffer, ConversationDictationAudioPipeWriter { _, _, _, _ -> 0 })
            val stream = checkNotNull(capture.openProviderStream {})
            try {
                assertTrue(stream.start())
                val accounted = AtomicReference<Boolean>()
                val closed = CountDownLatch(1)
                stream.endFeedAfterProviderTerminal {
                    accounted.set(buffer.hasPending || stream.chunkId() != null)
                    closed.countDown()
                }
                closed.awaitSignal()
                assertEquals(true, accounted.get())
                assertArrayEquals(TEST_CALLER_AUDIO_PCM, checkNotNull(buffer.poll()).pcm)
            } finally {
                stream.closeAndDiscard(capture)
            }
        }
    }

    private fun endFeedAndAwait(
        stream: ConversationDictationCallerAudioStream,
        failures: List<ConversationDictationCallerAudioFailure>? = null,
        afterEnd: () -> Unit = {},
    ): List<ConversationDictationCallerAudioFailure> {
        val snapshot = AtomicReference<List<ConversationDictationCallerAudioFailure>>(emptyList())
        val closed = CountDownLatch(1)
        stream.endFeedAfterProviderTerminal {
            if (failures != null) snapshot.set(failures.toList())
            closed.countDown()
        }
        afterEnd()
        closed.awaitSignal()
        return snapshot.get()
    }

    private companion object {
        const val RACE_ATTEMPTS = 200
    }
}
