package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * A recording that waits behind another chat's dictation can end by itself. The recorder keeps that failure for the
 * first request, which only comes when the recording is promoted. Uses the real recorder owner, buffer and stream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCutShortFollowUpTest {
    private val captures = mutableListOf<ConversationDictationCallerAudio>()
    private val heard = ByteArrayOutputStream()
    private val drafts = mutableMapOf<String, TextFieldValue>()
    private val sent = mutableListOf<String>()
    private var lostMicrophone = false

    /** Whether Android hands out the microphone, and how often it was given back. */
    private var microphoneFree = true
    private var releases = 0
    private var session: DictationStreamSession? = null

    /** The recorder delivers its words at once and then waits for this before it goes on. */
    private var recorderGoesOn = CountDownLatch(0)

    /** The answer the first chat's send waits for: whether it is handed over. */
    private val firstSend = CompletableDeferred<Boolean>()
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val owner = ConversationDictationCaptureOwner { newCapture().also { captures += it } }
    private val platform = DictationRecorderPlatform(owner) { session = it }
    private val first = ConversationDictationTarget("a", "first", TextFieldValue(), 0L, ConversationDictationMode.InApp)
    private val controller =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, group -> ConversationDictationDraftSnapshot(drafts[group] ?: TextFieldValue(), 0L) },
            writeDraft = { _, group, _, value ->
                drafts[group] = value
                0L
            },
            providerDisclosureAccepted = { true },
            tryAcquireMicrophone = { microphoneFree },
            releaseMicrophone = { releases += 1 },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { delay, action ->
                timers += delay to action
                ConversationDictationTimeoutHandle {}
            },
            targetValidationScope = CoroutineScope(Dispatchers.Unconfined),
            sendTranscriptIfOriginUnchanged = { request ->
                if (request.groupIdHex == "first" && !firstSend.await()) {
                    if (request.reserveDispatch()) request.onDispatchRejectedBeforeTransport()
                    false
                } else {
                    val accepted = request.beginDispatch()
                    if (accepted) sent += request.payload
                    accepted.also { if (it) request.onPendingShown() }
                }
            },
        ).apply {
            nextSessionId = 1L
            state = ConversationDictationState.Processing(1L, first)
            finishRequested = true
            foregroundMicrophoneRequired = false
        }

    /** Ends the threads of the recorder and the stream. */
    @After
    fun tearDown() {
        recorderGoesOn.countDown()
        captures.forEach { it.discard {} }
    }

    /** The controller heard of the full buffer while the recording still waited for its turn. */
    @Test
    fun fullBufferKnownBeforeItsTurnStillDrains() = assertDrains(lost = false, reported = true)

    /** The recording gets its turn before the controller hears of the full buffer. */
    @Test
    fun fullBufferUnknownAtItsTurnStillDrains() = assertDrains(lost = false, reported = false)

    /** The controller heard of the lost microphone while the recording still waited for its turn. */
    @Test
    fun lostMicrophoneKnownBeforeItsTurnStillDrains() = assertDrains(lost = true, reported = true)

    /** The recording gets its turn before the controller hears of the lost microphone. */
    @Test
    fun lostMicrophoneUnknownAtItsTurnStillDrains() = assertDrains(lost = true, reported = false)

    /** Whatever ended the recorder, the words before it reach the draft without a tap on Retry. */
    private fun assertDrains(
        lost: Boolean,
        reported: Boolean,
    ) {
        queueRecordingThatEnds(lost, reported)

        controller.complete(first)
        answer("spoken")

        assertEquals("spoken", drafts["second"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
    }

    /** The recorder is still open when the recording gets its turn, and loses the microphone before the answer. */
    @Test
    fun microphoneLostJustAfterItsTurnStillDrains() = assertDrainsAfterItsTurn(lost = true)

    /** The buffer fills up just after the recording got its turn. */
    @Test
    fun bufferFullJustAfterItsTurnStillDrains() = assertDrainsAfterItsTurn(lost = false)

    private fun assertDrainsAfterItsTurn(lost: Boolean) {
        promoteWhileRecording(lost)
        endRecorder()

        answer("spoken")

        assertEquals("spoken", drafts["second"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
    }

    /** No request is open when the microphone is lost, so the next one brings the news. */
    @Test
    fun microphoneLostBetweenTwoRequestsStillDrains() {
        promoteWhileRecording(lost = true)
        awaitCondition("the recording never got its request") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true
        }
        timers.clear()
        session?.listener?.onError(ConversationDictationFailure.RecognizerBusy)
        heard.reset()
        session = null
        endRecorder()
        passFirstRetry()

        answer("spoken")

        assertEquals("spoken", drafts["second"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
    }

    /** The recording already ended, so another app that took the microphone meanwhile must not cost its audio. */
    @Test
    fun microphoneTakenAfterTheRecorderEndedBetweenTwoRequestsCostsNothing() {
        promoteWhileRecording(lost = true)
        awaitCondition("the recording never got its request") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true
        }
        timers.clear()
        session?.listener?.onError(ConversationDictationFailure.RecognizerBusy)
        val releasedBefore = releases
        microphoneFree = false
        heard.reset()
        session = null
        endRecorder()
        passFirstRetry()

        answer("spoken")

        assertEquals("spoken", drafts["second"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
        assertEquals("the microphone is given back once", releasedBefore + 1, releases)
        assertFalse(controller.ownsMicrophone)
    }

    /** Everything so far is answered, no request is open, and the microphone goes. Send must not lose the rest. */
    @Test
    fun sendAfterAMicrophoneLostBetweenTwoRequestsWaitsForReview() = assertSendBetweenRequestsWaits(reported = true)

    /** Send comes before the controller hears that the recorder ended. */
    @Test
    fun sendJustBeforeTheLossIsReportedWaitsForReview() = assertSendBetweenRequestsWaits(reported = false)

    /** A recording that never waited for its turn has the same gap between two requests. */
    @Test
    fun sendOfAnOrdinaryRecordingThatLostTheMicrophoneWaitsForReview() {
        assertSendBetweenRequestsWaits(reported = true, ordinary = true)
    }

    private fun assertSendBetweenRequestsWaits(
        reported: Boolean,
        ordinary: Boolean = false,
    ) {
        promoteWhileRecording(lost = true)
        if (ordinary) controller.followUp.promotedRecordingSessionId = null
        answer("spoken")
        endRecorder(reported)

        controller.send()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("$sent", sent.isEmpty())
        assertEquals("spoken", drafts["second"]?.text)
    }

    /** The service was busy, and then Android muted the microphone. The recording already ended, so it only drains. */
    @Test
    fun aMutedMicrophoneAfterTheRecorderEndedCostsNothing() = assertMutedAfterTheEndDrains(reported = true)

    /** The next request is due before the controller hears that the recorder ended. */
    @Test
    fun aMutedMicrophoneBeforeTheEndIsReportedCostsNothing() = assertMutedAfterTheEndDrains(reported = false)

    private fun assertMutedAfterTheEndDrains(reported: Boolean) {
        promoteWhileRecording(lost = true)
        awaitCondition("the recording never got its request") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true
        }
        timers.clear()
        session?.listener?.onError(ConversationDictationFailure.RecognizerBusy)
        platform.access = ConversationDictationMicrophoneAccess.MicrophoneMuted
        heard.reset()
        session = null
        endRecorder(reported)
        passFirstRetry()

        answer("spoken")

        assertEquals("spoken", drafts["second"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
    }

    /** A Send tapped after the loss does not know that the end of the message is missing. */
    @Test
    fun sendAfterAMicrophoneLostJustAfterItsTurnWaitsForReview() {
        promoteWhileRecording(lost = true)
        endRecorder()
        controller.send()

        answer("spoken")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("spoken", drafts["second"]?.text)
    }

    /** Send meant the whole message. Without its end it waits in the draft, where the person can finish or send it. */
    @Test
    fun sendOfARecordingThatEndedByItselfWaitsForReview() {
        queueRecordingThatEnds(lost = false, reported = false)
        controller.send()
        assertEquals(
            ConversationDictationDeliveryMode.SendOnFinish,
            controller.followUp.queue
                .single()
                .mode,
        )

        controller.complete(first)
        answer("spoken")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("spoken", drafts["second"]?.text)
    }

    /** Its turn comes early when the first chat's send steps aside. Its missing end still keeps it from being sent. */
    @Test
    fun aCutShortSendThatOvertakesAHeldSendWaitsForReview() {
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        queueRecordingThatEnds(lost = false, reported = false)
        controller.send()

        controller.validateAndDeliverTranscript(1L, first, "earlier")
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        answer("spoken")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("spoken", drafts["second"]?.text)
        firstSend.complete(true)
        assertEquals(listOf("earlier"), sent)
        assertEquals("spoken", drafts["second"]?.text)
    }

    /** A send beside the slot is refused while the live recording waits to ask a busy service again. */
    @Test
    fun aSendRefusedBesideARecordingThatWaitsForTheServiceCostsNeitherItsWords() {
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        recorderGoesOn = CountDownLatch(1)
        assertTrue(controller.queueDictation("a", "second", null))
        controller.validateAndDeliverTranscript(1L, first, "earlier")
        awaitCondition("the second recording never got its request") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true
        }
        timers.clear()
        session?.listener?.onError(ConversationDictationFailure.RecognizerBusy)
        val askAgain = timers.first { it.first == FIRST_RETRY_MILLIS }.second
        val waiting = controller.state

        firstSend.complete(false)

        assertEquals("earlier", drafts["first"]?.text)
        assertEquals("the recording goes on", waiting, controller.state)
        assertTrue("its audio waits", owner.hasPending())
        heard.reset()
        session = null
        ShadowSystemClock.advanceBy(Duration.ofMillis(FIRST_RETRY_MILLIS))
        askAgain()
        controller.paste()
        recorderGoesOn.countDown()
        awaitCondition { captures.last().closed }
        answer("spoken")
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
        assertEquals("spoken", drafts["second"]?.text)
        assertEquals("earlier", drafts["first"]?.text)
    }

    /** Queues a recording that ends by itself. [reported] says whether the controller hears of it before its turn. */
    private fun queueRecordingThatEnds(
        lost: Boolean,
        reported: Boolean,
    ) {
        lostMicrophone = lost
        // A recorder that ended before it was queued would tell the controller at once.
        recorderGoesOn = CountDownLatch(1)
        assertTrue(controller.queueDictation("a", "second", null))
        recorderGoesOn.countDown()
        awaitCondition { captures.last().closed }
        if (reported) shadowOf(Looper.getMainLooper()).idle()
        val phase =
            controller.followUp.queue
                .single()
                .phase
        assertEquals(reported, phase == ConversationDictationFollowUpOwner.Phase.Sealed)
    }

    /** Gives a queued recording its turn while its recorder is still open. */
    private fun promoteWhileRecording(lost: Boolean) {
        lostMicrophone = lost
        recorderGoesOn = CountDownLatch(1)
        assertTrue(controller.queueDictation("a", "second", null))
        controller.complete(first)
        assertFalse("still recording", controller.finishRequested || captures.last().closed)
    }

    /** The recorder ends by itself. [reported] says whether the controller hears of it at once. */
    private fun endRecorder(reported: Boolean = true) {
        recorderGoesOn.countDown()
        awaitCondition { captures.last().closed }
        if (reported) shadowOf(Looper.getMainLooper()).idle()
    }

    /** Lets the wait before the next request pass, and with it every shorter one. */
    private fun passFirstRetry() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(FIRST_RETRY_MILLIS))
        timers.filter { it.first <= FIRST_RETRY_MILLIS }.forEach { it.second() }
    }

    /** Lets the service answer once it has received the whole request. */
    private fun answer(text: String) {
        awaitCondition("the request never got its audio: ${controller.state}") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true || controller.state is ConversationDictationState.Failed
        }
        assertNotEquals("no request", null, session)
        session?.listener?.onResult(text)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Records [RECORDED] into a buffer that has no room for more. */
    private fun newCapture() =
        ConversationDictationCallerAudio(
            device = EndingRecorder(lostMicrophone, recorderGoesOn),
            buffer =
                ConversationDictationAudioChunkBuffer(
                    sessionId = 2L,
                    chunkBytes = RECORDED.size,
                    maxBufferedBytes = RECORDED.size,
                ),
            pipeWriter = { _, source, offset, length ->
                heard.write(source, offset, length)
                length
            },
        )

    /**
     * Delivers [RECORDED] and then fails, or goes on until the buffer is full. While [goesOn] is closed it holds the
     * next read, which then brings only silence.
     */
    private class EndingRecorder(
        private val fails: Boolean,
        private val goesOn: CountDownLatch,
    ) : ConversationDictationAudioCaptureDevice {
        private var delivered = false
        override val initialized = true
        override val recording = true

        override fun start() = Unit

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            if (!waitForSamples) return 0
            if (delivered && goesOn.count > 0L) {
                goesOn.await()
                target.fill(0)
                return target.size
            }
            if (delivered && fails) return -1
            delivered = true
            target.fill(LOUD, 0, RECORDED.size / 2)
            return RECORDED.size / 2
        }

        override fun stop() = Unit

        override fun release() = Unit
    }

    private companion object {
        const val LOUD: Short = 0x4000

        /** The wait before a recording asks a failed service again for the first time. */
        const val FIRST_RETRY_MILLIS = 500L

        /** The PCM of one read. */
        val RECORDED = byteArrayOf(0, 0x40, 0, 0x40)
    }
}
