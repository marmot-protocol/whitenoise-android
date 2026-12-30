package dev.ipf.whitenoise.android.audio

import android.content.pm.ServiceInfo
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * What changes hands when a recording goes ahead of an older one, or a Send comes back to the session slot: the
 * commands of the controls, and the foreground service of a recorder that is still closing. These cases hold that
 * Cancel, Paste and Send act on the dictation the controls show, and that a Send keeps a service through the handover.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationAsideHandoffTest {
    /** The answer every membership check waits for in the cases that hold it. */
    private val membership = CompletableDeferred<ConversationDictationTargetValidation>()

    /**
     * Queues a second recording for chat "group" with Send, lets the first dictation reach its held Send, and starts a
     * recording for chat "bob", which goes ahead of the second recording and is still open in the slot.
     */
    private fun DictationFollowUpFixture.bobRecordsAheadOfASealedRecording() {
        assertTrue(controller.continueDictation())
        controller.send()
        platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, target, "first")
        assertTrue(controller.queueDictation("account", "bob", null))
        assertEquals(3L, controller.state.sessionId)
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
    }

    /** A registration accepted while Bob closes may be reused without starting Bob's cancelled recognizer. */
    @Test
    fun readyWhileClosingLetsTheQueuedRecordingTranscribe() {
        val fixture = closingBeforePromotion()
        val controller = fixture.controller
        val starts = fixture.serviceStartRequests
        controller.onDurableServiceReady(requireNotNull(controller.notificationSessionToken))
        assertTrue(controller.foregroundLease.ready)
        fixture.transcribeAfterClosure()
        assertEquals(starts, fixture.serviceStartRequests)
    }

    /** A rejected promotion belongs to the closing recorder, never to the sealed recording waiting behind it. */
    @Test
    fun rejectionWhileClosingLetsTheQueuedRecordingRequestItsOwnService() {
        val fixture = closingBeforePromotion()
        val controller = fixture.controller
        val starts = fixture.serviceStartRequests
        controller.onDurableServiceStartFailed(requireNotNull(controller.notificationSessionToken))
        fixture.transcribeAfterClosure()
        assertEquals(starts + 1, fixture.serviceStartRequests)
    }

    /** Even if the cancelled start never answers, the next session gets a live promotion handshake. */
    @Test
    fun closureBeforeTheServiceAnswersDoesNotLeaveTheQueueWaiting() {
        val fixture = closingBeforePromotion()
        val controller = fixture.controller
        val oldToken = requireNotNull(controller.notificationSessionToken)
        fixture.transcribeAfterClosure()
        controller.onDurableServiceStartFailed(oldToken)
        assertEquals(listOf("first", "second"), fixture.sent)
    }

    /** Hold the platform reply to the request for Bob's open capture until cancellation. */
    private fun closingBeforePromotion(): DictationFollowUpFixture {
        val fixture = heldSendFixture()
        fixture.deferServiceReady = true
        fixture.bobRecordsAheadOfASealedRecording()
        fixture.endSend("group")
        fixture.platform.holdsSessionCaptureClosure = true
        fixture.controller.cancel()
        assertNull(fixture.controller.state.sessionId)
        assertTrue(fixture.controller.foregroundLease.releaseDeferred)
        assertFalse(fixture.controller.foregroundLease.ready)
        fixture.deferServiceReady = false
        return fixture
    }

    /** Require the actual recognizer to start before providing a transcript. */
    private fun DictationFollowUpFixture.transcribeAfterClosure() {
        val before = platform.recognizers
        // The fixture does not run scheduled timeouts. Let Android finish unbinding the previous recognizer.
        ShadowSystemClock.advanceBy(Duration.ofMillis(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS))
        platform.closeSessionCapture()
        assertEquals(2L, controller.state.sessionId)
        assertEquals(before + 1, platform.recognizers)
        deliverSlot("second")
        assertEquals(listOf("first", "second"), sent)
    }

    /** Bob's old notification must not be able to delete another chat's recording while his recorder closes. */
    @Test
    fun staleCancelDuringClosureCannotDiscardTheQueuedRecording() {
        val fixture = heldSendFixture()
        fixture.bobRecordsAheadOfASealedRecording()
        fixture.endSend("group")
        val controller = fixture.controller
        val host =
            object : ConversationDictationServiceHost {
                override val conversationDictation = controller
                override val notificationSendAllowed = true
            }
        val previous = ConversationDictationForegroundService.hostResolver
        val lifecycle = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
        try {
            ConversationDictationForegroundService.hostResolver = { host }
            val service = lifecycle.get()
            val adapter = service.foreground.dictation
            val card = { buildConversationDictationNotification(service, controller, adapter::actionIntent) }
            val cancel = shadowOf(card().actions.first().actionIntent).savedIntent
            assertEquals(ConversationDictationForegroundService.ACTION_CANCEL, cancel.action)
            fixture.platform.holdsSessionCaptureClosure = true
            controller.cancel()
            val closingActions = card().actions.orEmpty()
            adapter.onStartCommand(cancel, 2)
            assertTrue(controller.hasDurableSession)
            assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
            assertTrue(closingActions.isEmpty())
            fixture.transcribeAfterClosure()
        } finally {
            ConversationDictationForegroundService.hostResolver = previous
            lifecycle.destroy()
        }
    }

    /** Send and Paste finish the recording that is open in the slot, not an older one that waits for its own chat. */
    @Test
    fun sendFinishesTheOpenRecordingThatWentAheadOfAWaitingOne() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        assertTrue(controller.captureInProgress)
        assertTrue(controller.completionActionsEnabled)
        assertFalse(controller.followUpAwaitingPrevious)
        assertNull(controller.processingDeliveryMode)

        controller.send()

        assertTrue(controller.finishRequested)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.processingDeliveryMode)
        fixture.deliverSlot("third")
        fixture.endSend("group")
        fixture.deliverSlot("second")
        assertEquals(listOf("third", "first", "second"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /** Cancel ends the recording that is open in the slot and keeps the older one that waits for its own chat. */
    @Test
    fun cancelEndsTheOpenRecordingAndKeepsTheOneThatWaits() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()

        controller.cancel()

        assertTrue(fixture.platform.discarded.isEmpty())
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
        assertEquals(1L, controller.state.sessionId)
        fixture.endSend("group")
        fixture.deliverSlot("second")
        assertEquals(listOf("first", "second"), fixture.sent)
    }

    /**
     * A Send that comes back while a recording still waits behind it has the commands it had before it left: the
     * waiting recording owns them first, and the Send has its Cancel and Paste once that recording is discarded.
     */
    @Test
    fun aSendThatComesBackLeavesTheCommandsToTheRecordingBehindItFirst() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        controller.cancel()
        assertEquals(1L, controller.state.sessionId)
        assertTrue(controller.followUpAwaitingPrevious)
        assertFalse(controller.completionActionsEnabled)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.processingDeliveryMode)

        controller.cancel()

        assertEquals(listOf(2L), fixture.platform.discarded)
        assertEquals(1L, controller.state.sessionId)
        assertFalse(controller.followUpAwaitingPrevious)
        controller.paste()
        assertTrue(fixture.sent.isEmpty())
        assertEquals("first", fixture.drafts["group"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /**
     * Cancels chat "bob"'s open recording while its recorder stays open. The first Send stays beside the slot until
     * that recorder is closed, and the service keeps its microphone registration until then.
     */
    private fun DictationFollowUpFixture.bobIsCancelledWhileTheSendIsBesideTheSlot() {
        platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, target, "first")
        assertTrue(controller.queueDictation("account", "bob", null))
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        platform.holdsSessionCaptureClosure = true
        controller.cancel()
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        assertTrue(controller.foregroundMicrophoneRequired)
    }

    /**
     * A Send that waits beside the slot for the cancelled recorder to close comes back under that recorder's foreground
     * service: the app goes to the background before the recorder is closed, and the service is neither stopped nor
     * asked for again, only narrowed to what a Send needs.
     */
    @Test
    fun aSendThatComesBackAfterARecorderClosesKeepsTheServiceInTheBackground() {
        val fixture = heldSendFixture(membership)
        val controller = fixture.controller
        fixture.bobIsCancelledWhileTheSendIsBesideTheSlot()
        val registration = controller.notificationSessionToken
        val requests = fixture.serviceStartRequests

        controller.onAppBackgrounded()
        fixture.platform.closeSessionCapture()

        assertTrue(controller.hasDurableSession)
        assertEquals(registration, controller.notificationSessionToken)
        assertEquals(requests, fixture.serviceStartRequests)
        assertEquals(0, fixture.serviceStops)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, controller.foregroundServiceType)
        assertTrue(controller.state is ConversationDictationState.Processing)
        membership.complete(ConversationDictationTargetValidation.Available)
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(1, fixture.serviceStops)
        assertFalse(controller.hasDurableSession)
    }

    /** A Send whose membership check answers before the recorder is closed keeps the service as well. */
    @Test
    fun aSendThatStartsItsHandoverWhileARecorderClosesKeepsTheService() {
        val fixture = heldSendFixture(membership)
        val controller = fixture.controller
        fixture.bobIsCancelledWhileTheSendIsBesideTheSlot()
        val registration = controller.notificationSessionToken

        membership.complete(ConversationDictationTargetValidation.Available)
        controller.onAppBackgrounded()
        fixture.platform.closeSessionCapture()

        assertTrue(controller.hasDurableSession)
        assertEquals(registration, controller.notificationSessionToken)
        assertEquals(0, fixture.serviceStops)
        assertFalse(controller.foregroundMicrophoneRequired)
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
        assertEquals(1, fixture.serviceStops)
    }

    /**
     * A Send that ends beside the slot before the cancelled recorder is closed asks for no service of its own, and the
     * recorder keeps its registration until it is closed.
     */
    @Test
    fun aSendThatEndsWhileARecorderClosesStartsNoService() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobIsCancelledWhileTheSendIsBesideTheSlot()
        val requests = fixture.serviceStartRequests

        fixture.endSend("group")
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertTrue(controller.hasDurableSession)
        assertEquals(0, fixture.serviceStops)
        fixture.platform.closeSessionCapture()

        assertEquals(requests, fixture.serviceStartRequests)
        assertEquals(1, fixture.serviceStops)
        assertFalse(controller.hasDurableSession)
        assertEquals(listOf("first"), fixture.sent)
    }

    /**
     * A recording that waited does not take the slot while the cancelled recorder before it is still closing, so the
     * service keeps its microphone type until that recorder is closed. Then the recording takes the slot under the
     * same registration, without a stop and a new start, and the type narrows to what a recording that is already
     * recorded needs. A Dictate after the queue is done starts instead of being refused as a closing microphone.
     */
    @Test
    fun theServiceKeepsItsMicrophoneTypeUntilTheCancelledRecorderCloses() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        fixture.endSend("group")
        fixture.platform.holdsSessionCaptureClosure = true
        val registration = controller.notificationSessionToken
        val requests = fixture.serviceStartRequests

        controller.cancel()

        val microphone = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        assertEquals(microphone, controller.foregroundServiceType and microphone)
        assertNull(controller.state.sessionId)
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
        fixture.platform.closeSessionCapture()
        fixture.scheduler.advanceBy(ConversationDictationController.CALLER_AUDIO_FAILURE_CLOSE_TIMEOUT_MILLIS)
        assertEquals(0, fixture.platform.forcedCloseAttempts)
        assertEquals(2L, controller.state.sessionId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, controller.foregroundServiceType)
        assertEquals(registration, controller.notificationSessionToken)
        assertEquals(requests, fixture.serviceStartRequests)
        assertEquals(0, fixture.serviceStops)
        fixture.deliverSlot("second")
        assertEquals(listOf("first", "second"), fixture.sent)
        assertEquals(1, fixture.serviceStops)
        val access = controller.requestFreshComposerStart("account", "carol", TextFieldValue(), null)
        assertEquals(ConversationDictationComposerPhase.Ready, access.phase)
        assertEquals("carol", controller.state.target?.groupIdHex)
        assertTrue(controller.captureInProgress)
    }

    /** Cancellation retries one stalled close without admitting the waiting recording on the timer alone. */
    @Test
    fun stalledCancellationRetriesOnlyTheClosingRecorder() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        fixture.endSend("group")
        fixture.platform.holdsSessionCaptureClosure = true
        controller.cancel()

        val deadline = ConversationDictationController.CALLER_AUDIO_FAILURE_CLOSE_TIMEOUT_MILLIS
        fixture.scheduler.advanceBy(deadline - 1)
        assertEquals(0, fixture.platform.forcedCloseAttempts)
        fixture.scheduler.advanceBy(1)
        assertEquals(1, fixture.platform.forcedCloseAttempts)
        assertTrue(controller.foregroundLease.releaseDeferred)
        assertNull(controller.state.sessionId)
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })

        fixture.platform.closeSessionCapture()
        assertFalse(controller.foregroundLease.releaseDeferred)
        assertEquals(2L, controller.state.sessionId)
        fixture.deliverSlot("second")
        assertEquals(listOf("first", "second"), fixture.sent)
        assertEquals(1, fixture.serviceStops)
    }

    /**
     * A tap on controls that were painted for chat "bob"'s recording does nothing once the slot changed hands and the
     * waiting recording owns the commands. A tap on the controls as they are now still discards that recording.
     */
    @Test
    fun aTapOnOlderControlsDoesNotReachTheRecordingThatWaits() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        val painted = controller.commandOwner
        assertEquals(3L, painted.sessionId)
        controller.cancel()
        assertEquals(2L, controller.commandOwner.sessionId)

        controller.runShownCommand(painted, controller::cancel)

        assertTrue(fixture.platform.discarded.isEmpty())
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
        controller.runShownCommand(controller.commandOwner, controller::cancel)
        assertEquals(listOf(2L), fixture.platform.discarded)
    }
}
