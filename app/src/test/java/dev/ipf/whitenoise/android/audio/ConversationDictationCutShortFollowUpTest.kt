package dev.ipf.whitenoise.android.audio

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * A recording that waits behind another chat's dictation can end by itself. The recorder keeps that failure for the
 * first request, which only comes when the recording is promoted. Uses the real recorder owner, buffer and stream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class ConversationDictationCutShortFollowUpTest : ConversationDictationEndingRecorderHarness() {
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
        serviceIsBusy()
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
        serviceIsBusy()
        val releasedBefore = releases
        microphoneFree = false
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
        serviceIsBusy()
        platform.access = ConversationDictationMicrophoneAccess.MicrophoneMuted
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
}
