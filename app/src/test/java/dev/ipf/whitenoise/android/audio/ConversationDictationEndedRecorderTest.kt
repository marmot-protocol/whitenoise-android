package dev.ipf.whitenoise.android.audio

import android.os.Looper
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureAction
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureRecovery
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
import java.util.concurrent.CountDownLatch

/**
 * The recorder ends by itself while its audio still waits for the speech service. A recording that the person finished
 * needs no microphone any more, so its words reach the draft without a tap on Retry, and Send leaves them for review.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class ConversationDictationEndedRecorderTest : ConversationDictationEndingRecorderHarness() {
    private enum class Finish { Send, Paste, Silence }

    /** The service is busy, the recorder ends, and Send comes after the controller could hear of it. */
    @Test
    fun anOrdinarySendWhileTheServiceIsBusyDrains() = assertDrainsWhileBusy(Finish.Send, reported = true)

    /** Send comes before the controller could hear that the recorder ended. */
    @Test
    fun anOrdinarySendJustBeforeTheReportDrains() = assertDrainsWhileBusy(Finish.Send, reported = false)

    /** Paste in the same gap. */
    @Test
    fun anOrdinaryPasteWhileTheServiceIsBusyDrains() = assertDrainsWhileBusy(Finish.Paste, reported = true)

    /** The chosen silence ends the recording in the same gap. */
    @Test
    fun anOrdinarySilenceFinishWhileTheServiceIsBusyDrains() = assertDrainsWhileBusy(Finish.Silence, reported = true)

    /** A recording that waited for its turn is finished before its next request notices the end. */
    @Test
    fun aPromotedSendWhileTheServiceIsBusyDrains() {
        assertDrainsWhileBusy(Finish.Send, reported = true, promoted = true)
    }

    private fun assertDrainsWhileBusy(
        finish: Finish,
        reported: Boolean,
        promoted: Boolean = false,
    ) {
        promoteWhileRecording(lost = true)
        if (!promoted) controller.followUp.promotedRecordingSessionId = null
        serviceIsBusy()
        endRecorder(reported)
        finish(finish)
        shadowOf(Looper.getMainLooper()).idle()
        passFirstRetry()

        assertAnswerWaitsInTheDraft()
    }

    /** The person already finished, and the open request brings the news that the recorder failed while it closed. */
    @Test
    fun aFailureWhileTheFinishedRecorderClosesDrains() {
        promoteWhileRecording(lost = true)
        controller.followUp.promotedRecordingSessionId = null
        val open = requireNotNull(session).listener
        controller.send()
        open.onCallerAudioFailure(ConversationDictationCallerAudioFailure.CaptureFailed) { true }

        assertAnswerWaitsInTheDraft()
    }

    /** Another app takes the microphone from a recording that waited for its turn. Nobody has finished it yet. */
    @Test
    fun aPromotedRecordingThatAndroidSilencesKeepsItsAudioForRetry() {
        silencedMicrophone = true
        promoteWhileRecording(lost = true)
        endRecorder()

        assertSilencedRecordingWaitsForRetry()
    }

    /** The same warning is shown when the recorder stops between recognition requests. */
    @Test
    fun aPromotedRecordingSilencedBetweenRequestsKeepsItsAudioForRetry() {
        silencedMicrophone = true
        promoteWhileRecording(lost = true)
        serviceIsBusy()
        endRecorder(reported = false)
        passFirstRetry()

        assertSilencedRecordingWaitsForRetry()
    }

    @Test
    fun pasteDuringRetryBackoffReportsTheSilencedMicrophone() = assertSilencedDuringBackoff(Finish.Paste)

    @Test
    fun sendDuringRetryBackoffReportsTheSilencedMicrophone() = assertSilencedDuringBackoff(Finish.Send)

    private fun assertSilencedDuringBackoff(finish: Finish) {
        silencedMicrophone = true
        promoteWhileRecording(lost = true)
        controller.followUp.promotedRecordingSessionId = null
        serviceIsBusy()
        endRecorder(reported = false)
        finish(finish)
        shadowOf(Looper.getMainLooper()).idle()
        passFirstRetry()

        assertSilencedRecordingWaitsForRetry()
    }

    /** The warning is still shown if Android took the microphone before the queued recording's turn. */
    @Test
    fun aRecordingSilencedBeforePromotionKeepsItsAudioForRetry() {
        silencedMicrophone = true
        queueRecordingThatEnds(lost = false, reported = true)

        controller.complete(first)

        assertSilencedRecordingWaitsForRetry()
    }

    private fun assertSilencedRecordingWaitsForRetry() {
        val failed = controller.state as? ConversationDictationState.Failed
        assertEquals("${controller.state}", ConversationDictationFailure.MicrophoneInUse, failed?.reason)
        assertTrue("its audio waits", owner.hasPending())
        assertNull("Retry has not run", drafts["second"])

        heard.reset()
        retry()
        assertAnswerWaitsInTheDraft()
    }

    /** Nobody finished yet: the recording must stop visibly, and its audio stays for Retry. */
    @Test
    fun anOrdinaryRecordingStillShowsThatItsRecorderEnded() {
        promoteWhileRecording(lost = true)
        controller.followUp.promotedRecordingSessionId = null
        serviceIsBusy()
        endRecorder()
        passFirstRetry()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("${controller.state}", controller.state is ConversationDictationState.Failed)
        assertTrue("its audio waits", owner.hasPending())
        retry()

        assertAnswerWaitsInTheDraft()
    }

    /** The microphone goes while the foreground service still starts. Its readiness starts the drain. */
    @Test
    fun aMicrophoneLostBeforeTheServiceIsReadyDrainsWhenItComes() = assertDrainsOnceTheServiceIsReady(finish = null)

    /** Paste in the same wait. */
    @Test
    fun aPasteBeforeTheServiceIsReadyDrainsWhenItComes() = assertDrainsOnceTheServiceIsReady(Finish.Paste)

    /** Send in the same wait. */
    @Test
    fun aSendBeforeTheServiceIsReadyDrainsWhenItComes() = assertDrainsOnceTheServiceIsReady(Finish.Send)

    /** The chosen silence ends the recording in the same wait. */
    @Test
    fun aSilenceFinishBeforeTheServiceIsReadyDrainsWhenItComes() = assertDrainsOnceTheServiceIsReady(Finish.Silence)

    private fun assertDrainsOnceTheServiceIsReady(finish: Finish?) {
        promoteBeforeTheServiceIsReady()
        endRecorder()
        finish?.let(::finish)
        assertNull("no request before the service is ready", session)
        assertFalse("${controller.state}", controller.state is ConversationDictationState.Failed)
        serviceReady()

        assertAnswerWaitsInTheDraft()
    }

    /** The service never comes. The audio stays for Retry. */
    @Test
    fun aServiceThatNeverComesKeepsTheAudioForRetry() {
        promoteBeforeTheServiceIsReady()
        endRecorder()
        timers
            .last { it.first == ConversationDictationController.FOREGROUND_READINESS_TIMEOUT_MILLIS }
            .second()

        assertTrue("${controller.state}", controller.state is ConversationDictationState.Failed)
        assertTrue("its audio waits", owner.hasPending())
        serviceStartsAtOnce = true
        retry()

        assertAnswerWaitsInTheDraft()
    }

    /** No draft can take the first words, so Retry keeps the Send. It must not send a message that lacks its end. */
    @Test
    fun retryAfterSendOfACutShortRecordingStaysForReview() {
        phrases = 2
        draftsRefused = true
        promoteWhileRecording(lost = true)
        controller.followUp.promotedRecordingSessionId = null
        answer("first")
        session = null
        endRecorder(reported = false)
        controller.send()
        openRequest()
        repeat(2) {
            session?.listener?.onError(ConversationDictationFailure.ProviderUnavailable)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("${controller.state}", controller.state is ConversationDictationState.Failed)
            retry()
        }
        draftsRefused = false

        answer("last")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("first last", drafts["second"]?.text)
    }

    /** A silenced recorder can report through the request that was active when Send closed capture. */
    @Test
    fun retryAfterASilencedSendKeepsTheDraftWhenTheFirstWriteFailed() {
        phrases = 2
        draftsRefused = true
        promoteWhileRecording(lost = true)
        controller.followUp.promotedRecordingSessionId = null
        answer("first")
        session = null
        openRequest()
        val open = requireNotNull(session).listener
        controller.send()
        open.onCallerAudioFailure(ConversationDictationCallerAudioFailure.Silenced) { true }

        val failed = controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.MicrophoneInUse, failed.cause ?: failed.reason)
        assertTrue(owner.hasPending())
        assertNull(drafts["second"])
        val captureCount = captures.size
        val action = dictationFailureRecovery(failed.cause ?: failed.reason)
        timers.clear()
        heard.reset()
        session = null
        dictationFailureAction(failed, controller, action, RuntimeEnvironment.getApplication())()
        endRecorder()
        openRequest()
        draftsRefused = false
        answer("last")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("first last", drafts["second"]?.text)
        assertEquals(captureCount, captures.size)
    }

    /** Losing audio focus can publish failure before a silenced recorder reports why it closed. */
    @Test
    fun theFirstRetryWorksAfterAFocusLossAndALateMuteReport() {
        phrases = 2
        silencedMicrophone = true
        promoteWhileRecording(lost = false)
        answer("first")
        session = null
        openRequest()
        controller.interruptForAudioFocusLoss()
        endRecorder()

        val failed = controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.Interrupted, failed.reason)
        assertTrue(owner.hasPending())
        retry()
        answer("last")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("first last", drafts["second"]?.text)
    }

    @Test
    fun retryTappedBeforeTheMutedRecorderClosesStillRecoversBothPhrases() {
        phrases = 2
        silencedMicrophone = true
        releaseAllowed = CountDownLatch(1)
        promoteWhileRecording(lost = false)
        answer("first")
        session = null
        openRequest()
        controller.interruptForAudioFocusLoss()
        assertTrue(controller.state is ConversationDictationState.Failed)
        assertTrue(owner.hasPending())
        assertFalse(captures.last().closed)

        timers.clear()
        heard.reset()
        session = null
        controller.retry()
        passFirstRetry()
        recorderGoesOn.countDown()
        releaseStarted.awaitSignal("the sealed recorder never reached native release")
        shadowOf(Looper.getMainLooper()).idle()
        openRequest()
        assertFalse("the recorder must still be held in native release", captures.last().closed)
        releaseAllowed.countDown()
        endRecorder()
        answer("last")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("first last", drafts["second"]?.text)
        assertEquals(1, captures.size)
    }

    /** Taps Retry and lets its request open. */
    private fun retry() {
        timers.clear()
        heard.reset()
        session = null
        controller.retry()
        openRequest()
    }

    /** Lets the short wait after the last recognizer pass, unless the request is already open. */
    private fun openRequest() {
        if (session == null) passFirstRetry()
        assertNotNull("${controller.state}", session)
    }

    /** Gives a queued recording its turn while the foreground service still starts. */
    private fun promoteBeforeTheServiceIsReady() {
        serviceStartsAtOnce = false
        promoteWhileRecording(lost = true)
        assertFalse("the service is not ready yet", controller.foregroundLease.ready)
    }

    /** Ends the recording as the person or the silence timer does. */
    private fun finish(how: Finish) {
        when (how) {
            Finish.Send -> controller.send()
            Finish.Paste -> controller.paste()
            Finish.Silence -> controller.completeAfterSilence(requireNotNull(controller.state.target))
        }
        assertTrue("$how did not finish", controller.finishRequested)
    }

    /** The whole recording is recognized once, reaches the draft, and is not sent. */
    private fun assertAnswerWaitsInTheDraft() {
        answer("spoken")
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
        assertEquals("spoken", drafts["second"]?.text)
        assertTrue("$sent", sent.isEmpty())
    }
}
