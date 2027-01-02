package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.OsConstants
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
class ConversationDictationCallerAudioProviderTerminalTest : ConversationDictationRecordedAudioHarness() {
    /** An idle provider end before any chunk is claimed closes the feed and leaves later audio queued. */
    @Test
    fun terminalBeforeClaimClosesTheFeedAtOnce() {
        val releaseRead = CountDownLatch(1)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture =
            ConversationDictationCallerAudio(
                object : ConversationDictationAudioCaptureDevice {
                    override val initialized = true
                    override val recording = true

                    override fun start() = Unit

                    override fun stop() = Unit

                    override fun release() = Unit

                    override fun read(
                        target: ShortArray,
                        waitForSamples: Boolean,
                    ): Int {
                        releaseRead.awaitSignal()
                        return 0
                    }
                },
                buffer,
                ConversationDictationAudioPipeWriter { _, _, _, length -> length },
            ) { 0L }
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        try {
            assertTrue(stream.start())
            val closed = CountDownLatch(1)
            stream.endFeedAfterProviderTerminal(callback = closed::countDown)
            closed.awaitSignal()
            assertTrue(failures.isEmpty())
            assertNull(stream.chunkId())
            assertNull(stream.requestVersion())
            assertFalse(stream.fullyFed())

            assertTrue(buffer.append(PCM, PCM.size, hasSpeech = true))
            assertArrayEquals(PCM, checkNotNull(buffer.poll()).pcm)
            assertTrue(failures.isEmpty())
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
            releaseRead.countDown()
        }
    }

    /** A terminal callback mid-write requeues the exact chunk with its identity and reports a pipe failure first. */
    @Test
    fun terminalMidWriteRequeuesTheExactChunkWithoutAStall() {
        val writes = AtomicInteger(0)
        val stalled = CountDownLatch(1)
        val worker = AtomicReference<Thread>()
        val buffer = pcmBuffer()
        // A frozen clock means the old path could only close through the stall deadline, never here.
        val capture =
            sealedCapture(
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
            val failuresAtClose = AtomicReference<List<ConversationDictationCallerAudioFailure>>()
            val closed = CountDownLatch(1)
            stream.endFeedAfterProviderTerminal {
                failuresAtClose.set(failures.toList())
                closed.countDown()
            }
            closed.awaitSignal()
            val feeder = checkNotNull(worker.get())
            feeder.join(2_000L)
            assertFalse(feeder.isAlive)
            val pipeFailed = listOf(ConversationDictationCallerAudioFailure.PipeFailed)
            assertEquals(pipeFailed, failuresAtClose.get())
            assertEquals(pipeFailed, failures.toList())
            assertFalse(stream.fullyFed())
            assertNull(stream.request())
            assertEquals(1L, stream.chunkId())
            assertEquals("1:4:0", stream.requestVersion())
            assertArrayEquals(PCM, checkNotNull(buffer.poll()).pcm)
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }

    /** A fully fed stream ignores the early-end path, so its accepted result still settles normally. */
    @Test
    fun fullyFedResultIsUnaffected() {
        val buffer = pcmBuffer()
        val capture = sealedCapture(buffer, ConversationDictationAudioPipeWriter { _, _, _, length -> length })
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        try {
            val fed = CountDownLatch(1)
            stream.onFeedClosed(fed::countDown)
            assertTrue(stream.start())
            fed.awaitSignal()
            assertTrue(stream.fullyFed())

            val closed = CountDownLatch(1)
            stream.endFeedAfterProviderTerminal(callback = closed::countDown)
            closed.awaitSignal()
            assertTrue(stream.fullyFed())
            assertNotNull(stream.request())
            assertEquals(1L, stream.chunkId())
            assertNotNull(stream.acknowledge("hello"))
            assertFalse(buffer.hasPending)
            assertTrue(failures.isEmpty())
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }

    /** A terminal during the final write requeues the chunk and reports a pipe failure once that write returns. */
    @Test
    fun terminalDuringTheFinalWriteRequeuesTheChunk() {
        assertTerminalDuringFinalWriteRequeuesChunk(context = null)
    }

    @Test
    fun terminalDuringTrailingContextCannotAcknowledgeTheRequest() {
        assertTerminalDuringFinalWriteRequeuesChunk(ConversationDictationContextEdges())
    }

    /** The actual Android callback must reach the controller with the exact silent claim still owned. */
    @Test
    fun emptyPlatformTerminalKeepsPartiallyFedSilentFinalChunkForCompletion() {
        for (terminal in listOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, null)) {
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

    /** A mark returned before digital silence finishes uses the same final-tail check as an empty result. */
    @Test
    fun punctuationOnAnUnfinishedSilentTailKeepsTheExactClaimForCompletion() {
        verifyEarlyPlatformTerminal(null, hasSpeech = false, expectedClaim = ClaimDisposition.SilentFinal, result = "?")
        verifyEarlyPlatformTerminal(null, hasSpeech = true, expectedClaim = ClaimDisposition.Requeued, result = "?")
    }

    /** Only a provider error, which reports itself, keeps the broken feed from being reported as well. */
    @Test
    fun speechBearingAndNonemptyPlatformTerminalsStillRequeuePartialInput() {
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = true,
            expectedClaim = ClaimDisposition.Requeued,
        )
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_CLIENT,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.RequeuedWithoutPipeFailure,
        )
        verifyEarlyPlatformTerminal(
            null,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.Requeued,
            result = "words",
        )
    }

    /** The pipe-failure callback precedes the result, but membership recovery still gets its words. */
    @Test
    fun earlySplitResultRemainsCopyableWhenTheDeletedReplyChatIsGone() = verifyEarlySplitReplyRemoval()

    /** A thin first reading and words received before the pipe fails are both copyable. */
    @Test
    fun earlySplitResultKeepsTheThinFirstReadingAfterChatRemoval() {
        verifyEarlySplitReplyRemoval(firstReading = "opening phrase remains")
    }

    /** Words from a settled piece remain copyable along with the next piece's early result. */
    @Test
    fun earlySplitResultKeepsThePreviousPieceAfterChatRemoval() {
        verifyEarlySplitReplyRemoval(firstPiece = "opening words remain")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun verifyEarlySplitReplyRemoval(
        firstReading: String? = null,
        firstPiece: String? = null,
    ) = runTest {
        val membership = CompletableDeferred<ConversationDictationTargetValidation>()
        val inWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val platform = PartialSplitPlatform(inWrite, releaseWrite)
        var deleted = false
        val f =
            fixture(
                draft = TextFieldValue(""),
                targetReplyAvailable = { it == null || !deleted },
                targetReplyDeleted = { it != null && deleted },
                targetValidator = { _, _ -> membership.await() },
                targetValidationScope = this,
                platform = platform,
            )
        val buffer = continuousBuffer()
        platform.audioBuffer = buffer
        platform.useRealAudioSettlements = true
        platform.pendingCallerAudio = true
        val speech = dictationSpeech(20, voice = 8_000, room = 1_600)
        capture(f, speech + dictationPcm(List(200) { 1_500 }) + speech)
        buffer.sealCurrentIfAtLeast(2)
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), REPLY_MESSAGE_ID))
        platform.listener.onReady()
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        when (firstReading) {
            null -> platform.listener.onError(ConversationDictationFailure.NoMatch)
            else -> platform.listener.onResult(firstReading)
        }
        if (firstPiece != null) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            platform.listener.onResult(firstPiece)
            val accepted = f.controller.recognition.transcript
            assertTrue(accepted, accepted.contains(firstPiece))
        }
        platform.useAndroidSession = true
        f.scheduler.advanceBy(RESTART_MILLIS)
        val looper = shadowOf(ApplicationProvider.getApplicationContext<Context>().mainLooper)
        try {
            assertTrue(f.controller.recognition.secondHearing.inProgress)
            looper.idle()
            inWrite.awaitSignal()
            deleted = true
            val words = "keep these words"
            deliverPlatformTerminal(null, words)
            closeFeed(platform.stream, releaseWrite)
            looper.idle()
            assertTrue(buffer.hasPending)

            membership.complete(ConversationDictationTargetValidation.DefinitelyRemoved)
            advanceUntilIdle()

            assertCopyableSplitReply(f.controller.state, words, firstReading, firstPiece)
            assertEquals(0, f.writes)
            assertFalse(buffer.hasPending)
        } finally {
            releaseWrite.countDown()
            f.controller.onTargetRemoved(ACCOUNT, GROUP)
            looper.idle()
        }
    }

    /** A removed chat exposes unsaved words for copying and drops the stale reply target. */
    private fun assertCopyableSplitReply(
        state: ConversationDictationState,
        words: String,
        firstReading: String?,
        firstPiece: String?,
    ) {
        val failed = state as? ConversationDictationState.Failed
        val retained = failed?.retainedTranscript.orEmpty()
        if (firstReading == null) {
            assertEquals(listOfNotNull(firstPiece, words).joinToString(" "), retained)
        } else {
            assertTrue(retained, retained.contains(words))
            assertTrue(retained, retained.contains(firstReading))
        }
        assertFalse(failed?.draftRecovered ?: true)
        assertNull(failed?.target?.replyToMessageIdHex)
    }

    /** Uses a real Android session for a split piece while keeping the controller fixture's buffer. */
    private inner class PartialSplitPlatform(
        private val inWrite: CountDownLatch,
        private val releaseWrite: CountDownLatch,
    ) : FakePlatform() {
        var useAndroidSession = false
        lateinit var stream: ConversationDictationCallerAudioStream
            private set

        /** Uses the Android provider session for the split piece that receives an early result. */
        @Suppress("ktlint:standard:function-signature") // Detekt counts the nested indentation.
        override fun createSession(
            listener: ConversationDictationRecognitionListener,
        ): ConversationDictationRecognitionSession {
            if (!useAndroidSession) return super.createSession(listener)
            useAndroidSession = false
            tracksCallerAudioDisposal = true
            val capture =
                sealedCapture(
                    checkNotNull(audioBuffer),
                    ConversationDictationAudioPipeWriter { _, _, offset, _ ->
                        if (offset == 0) {
                            2
                        } else {
                            inWrite.countDown()
                            releaseWrite.awaitSignal()
                            0
                        }
                    },
                )
            val onAudioFailure = mainThreadDictationCallerAudioFailure(listener, capture::acknowledgeFailure)
            stream = checkNotNull(capture.openProviderStream(onAudioFailure))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val component = ComponentName(context.packageName, "TestRecognitionService")
            return AndroidConversationDictationPlatformSession(
                SpeechRecognizer.createSpeechRecognizer(context, component),
                stream,
                listener,
                offline = null,
                providerIsCurrent = { true },
            )
        }
    }

    /** Unwritten audio is queued again whether the pipe or the provider failed first. */
    @Test
    fun independentWriteFaultsAndSpeechBearingBrokenPipesStillRequeue() {
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.Requeued,
            writeFault = WriteFault(OsConstants.EPIPE, beforeTerminal = true),
        )
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.Requeued,
            writeFault = WriteFault(OsConstants.EIO),
        )
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = true,
            expectedClaim = ClaimDisposition.Requeued,
            writeFault = WriteFault(OsConstants.EPIPE),
        )
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_CLIENT,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.RequeuedWithoutPipeFailure,
            writeFault = WriteFault(OsConstants.EPIPE),
        )
    }

    @Test
    fun silentClaimWithFollowingSpeechCannotBeReleasedAsFinalTail() {
        verifyEarlyPlatformTerminal(
            SpeechRecognizer.ERROR_NO_MATCH,
            hasSpeech = false,
            expectedClaim = ClaimDisposition.SilentWithFollowingSpeech,
        )
    }

    /** A failure can be taken while its audio is still being written, and is then not delivered a second time. */
    @Test
    fun aReportedFailureCanBeTakenBeforeItsFeedCloses() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val inWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val capture =
            sealedCapture(
                pcmBuffer(),
                ConversationDictationAudioPipeWriter { _, _, _, _ ->
                    inWrite.countDown()
                    releaseWrite.awaitSignal()
                    0
                },
            )
        val stream = checkNotNull(capture.openProviderStream {})
        val delivered = mutableListOf<ConversationDictationFailure>()
        val taken = mutableListOf<ConversationDictationFailure>()
        val session =
            AndroidConversationDictationPlatformSession(
                SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService),
                stream,
                object : ConversationDictationRecognitionListener by QuietRecognitionListener {
                    /** Records the ordinary delivery. */
                    override fun onError(error: ConversationDictationFailure) {
                        delivered += error
                    }
                },
                offline = null,
                providerIsCurrent = { true },
            )
        try {
            session.startWithCallerAudio()
            shadowOf(context.mainLooper).idle()
            inWrite.awaitSignal()
            assertFalse("nothing is reported yet", session.takeReportedFailure { taken += it })

            shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
                .triggerOnError(SpeechRecognizer.ERROR_NETWORK)
            shadowOf(context.mainLooper).idle()
            assertTrue("the delivery waits for the feed", delivered.isEmpty())
            assertTrue(session.takeReportedFailure { taken += it })
            closeFeed(stream, releaseWrite)
            shadowOf(context.mainLooper).idle()

            assertEquals(listOf(ConversationDictationFailure.Network), taken)
            assertTrue(delivered.isEmpty())
        } finally {
            releaseWrite.countDown()
            session.destroy()
            capture.discard {}
        }
    }

    private enum class ClaimDisposition {
        SilentFinal,
        SilentWithFollowingSpeech,
        Requeued,
        RequeuedWithoutPipeFailure,
    }

    private data class WriteFault(
        val errno: Int,
        val beforeTerminal: Boolean = false,
    )

    /** Ends the provider's request while audio is still written and checks who may still use that audio. */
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
        val pcm = if (hasSpeech) PCM else ByteArray(PCM.size)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 4, maxBufferedBytes = 8)
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech))
        if (expectedClaim == ClaimDisposition.SilentWithFollowingSpeech) {
            assertTrue(buffer.append(PCM, PCM.size, hasSpeech = true))
        }
        val capture =
            sealedCapture(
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
                SpeechRecognizer.createSpeechRecognizer(
                    context,
                    ComponentName(context.packageName, "TestRecognitionService"),
                ),
                stream,
                object : ConversationDictationRecognitionListener {
                    override fun onReady() = Unit

                    override fun onEndOfSpeech() = Unit

                    override fun onResult(transcript: String?) {
                        terminals += transcript
                    }

                    override fun onError(error: ConversationDictationFailure) {
                        terminals += error.name
                    }
                },
                offline = null,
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
            val delivered = result.takeUnless { it == "?" && expectedClaim == ClaimDisposition.SilentFinal }
            assertEquals(listOf(error?.toConversationDictationFailure()?.name ?: delivered), terminals)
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
        // A duplicate terminal of the opposite class cannot displace the first callback's type.
        val duplicate =
            if (error == SpeechRecognizer.ERROR_CLIENT || !result.isNullOrBlank()) {
                SpeechRecognizer.ERROR_NO_MATCH
            } else {
                SpeechRecognizer.ERROR_CLIENT
            }
        recognizer.triggerOnError(duplicate)
    }

    /** Checks what became of the claimed audio and whether the broken feed was reported. */
    private fun assertTerminalClaim(
        session: AndroidConversationDictationPlatformSession,
        buffer: ConversationDictationAudioChunkBuffer,
        pcm: ByteArray,
        failures: List<ConversationDictationCallerAudioFailure>,
        expectedClaim: ClaimDisposition,
    ) {
        assertFalse(session.callerAudioFullyFed())
        assertNull(session.acknowledgeCallerAudio("partial"))
        val pipeFailed = listOf(ConversationDictationCallerAudioFailure.PipeFailed)
        val unreported = expectedClaim == ClaimDisposition.RequeuedWithoutPipeFailure
        if (unreported || expectedClaim == ClaimDisposition.Requeued) {
            assertEquals(if (unreported) emptyList() else pipeFailed, failures)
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
                assertArrayEquals(PCM, checkNotNull(buffer.poll()).pcm)
            }
        }
    }

    private fun assertTerminalDuringFinalWriteRequeuesChunk(context: ConversationDictationContextEdges?) {
        val inWrite = CountDownLatch(1)
        val terminalSent = CountDownLatch(1)
        val buffer = pcmBuffer()
        val capture =
            sealedCapture(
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
            val failuresAtClose = AtomicReference<List<ConversationDictationCallerAudioFailure>>()
            val closed = CountDownLatch(1)
            stream.endFeedAfterProviderTerminal {
                failuresAtClose.set(failures.toList())
                closed.countDown()
            }
            terminalSent.countDown()
            closed.awaitSignal()
            val pipeFailed = listOf(ConversationDictationCallerAudioFailure.PipeFailed)
            assertEquals(pipeFailed, failuresAtClose.get())
            assertEquals(pipeFailed, failures.toList())
            assertFalse(stream.fullyFed())
            assertNull(stream.acknowledge("hello"))
            assertEquals(1L, stream.chunkId())
            assertEquals("1:4:0", stream.requestVersion())
            assertArrayEquals(PCM, checkNotNull(buffer.poll()).pcm)
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }

    /** A terminal before the claimed chunk wrote any byte requeues it unidentified and reports no pipe failure. */
    @Test
    fun terminalBeforeAnyByteOfAClaimRequeuesWithoutFailure() {
        val inWrite = CountDownLatch(1)
        val terminalSent = CountDownLatch(1)
        val buffer = pcmBuffer()
        val capture =
            sealedCapture(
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
            val closed = CountDownLatch(1)
            stream.endFeedAfterProviderTerminal { closed.countDown() }
            terminalSent.countDown()
            closed.awaitSignal()
            assertEquals(emptyList<ConversationDictationCallerAudioFailure>(), failures.toList())
            assertFalse(stream.fullyFed())
            assertNull(stream.chunkId())
            assertArrayEquals(PCM, checkNotNull(buffer.poll()).pcm)
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }

    /** A terminal callback racing the feeder's claim never closes the feed while the chunk is unaccounted for. */
    @Test
    fun terminalRacingAClaimLeavesTheChunkQueuedOrIdentified() {
        repeat(RACE_ATTEMPTS) {
            val buffer = pcmBuffer()
            val capture = sealedCapture(buffer, ConversationDictationAudioPipeWriter { _, _, _, _ -> 0 })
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
                assertArrayEquals(PCM, checkNotNull(buffer.poll()).pcm)
            } finally {
                stream.cancel()
                stream.closeProviderEnd()
                capture.discard {}
            }
        }
    }

    private fun pcmBuffer() =
        ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 4, maxBufferedBytes = 8).also {
            assertTrue(it.append(PCM, PCM.size, hasSpeech = true))
        }

    private fun sealedCapture(
        buffer: ConversationDictationAudioChunkBuffer,
        writer: ConversationDictationAudioPipeWriter,
    ): ConversationDictationCallerAudio =
        ConversationDictationCallerAudio(
            object : ConversationDictationAudioCaptureDevice {
                override val initialized = true
                override val recording = false

                override fun start() = throw AssertionError("sealed feed must not reopen the microphone")

                override fun read(
                    target: ShortArray,
                    waitForSamples: Boolean,
                ): Int = throw AssertionError("capture sealed")

                override fun stop() = Unit

                override fun release() = Unit
            },
            buffer,
            writer,
        ) { 0L }.also { it.finish {} }

    private companion object {
        val PCM = byteArrayOf(1, 2, 3, 4)

        const val RACE_ATTEMPTS = 200
    }
}
