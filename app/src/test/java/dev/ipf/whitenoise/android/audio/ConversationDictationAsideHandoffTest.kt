package dev.ipf.whitenoise.android.audio

import android.content.pm.ServiceInfo
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    /** Cancels chat "bob"'s open recording while its recorder stays open, which brings the first Send back. */
    private fun DictationFollowUpFixture.sendComesBackWhileBobsRecorderCloses() {
        platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, target, "first")
        assertTrue(controller.queueDictation("account", "bob", null))
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        platform.holdsSessionCaptureClosure = true
        controller.cancel()
        assertEquals(1L, controller.state.sessionId)
        assertTrue(controller.foregroundMicrophoneRequired)
    }

    /**
     * A Send that comes back while the cancelled recorder before it is still closing keeps that recorder's foreground
     * service: the app goes to the background before the recorder is closed, and the service is neither stopped nor
     * asked for again, only narrowed to what a Send needs.
     */
    @Test
    fun aSendThatComesBackWhileARecorderClosesKeepsTheServiceInTheBackground() {
        val fixture = heldSendFixture(membership)
        val controller = fixture.controller
        fixture.sendComesBackWhileBobsRecorderCloses()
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
        fixture.sendComesBackWhileBobsRecorderCloses()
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
     * A Send that came back and ends before the cancelled recorder is closed asks for no service of its own, and the
     * recorder keeps its registration until it is closed.
     */
    @Test
    fun aSendThatEndsWhileARecorderClosesStartsNoService() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.sendComesBackWhileBobsRecorderCloses()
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
     * Chat "bob"'s recording is cancelled after the first Send arrived, so the recording that waited for chat "group"
     * takes the slot while bob's recorder is still closing. That recorder's late closure still ends its service, and a
     * Dictate after the queue is done starts instead of being refused as a closing microphone.
     */
    @Test
    fun aRecorderThatClosesAfterTheRecordingBehindItTookTheSlotLetsALaterDictateStart() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
        fixture.platform.holdsSessionCaptureClosure = true

        controller.cancel()

        assertEquals(2L, controller.state.sessionId)
        fixture.deliverSlot("second")
        assertEquals(listOf("first", "second"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
        fixture.platform.closeSessionCapture()
        assertFalse(controller.hasDurableSession)
        val access = controller.requestFreshComposerStart("account", "carol", TextFieldValue(), null)
        assertEquals(ConversationDictationComposerPhase.Ready, access.phase)
        assertEquals("carol", controller.state.target?.groupIdHex)
        assertTrue(controller.captureInProgress)
    }

    /**
     * A recorder that closes while the recording that went ahead of it is still transcribed leaves its service to that
     * recording instead of stopping it, and a Dictate after that recording starts.
     */
    @Test
    fun aRecorderThatClosesWhileTheRecordingBehindItIsTranscribedLeavesItTheService() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.bobRecordsAheadOfASealedRecording()
        fixture.endSend("group")
        fixture.platform.holdsSessionCaptureClosure = true
        controller.cancel()
        val registration = controller.notificationSessionToken

        fixture.platform.closeSessionCapture()

        assertEquals(2L, controller.state.sessionId)
        assertTrue(controller.hasDurableSession)
        assertEquals(registration, controller.notificationSessionToken)
        assertEquals(0, fixture.serviceStops)
        fixture.deliverSlot("second")
        assertEquals(1, fixture.serviceStops)
        val access = controller.requestFreshComposerStart("account", "carol", TextFieldValue(), null)
        assertEquals(ConversationDictationComposerPhase.Ready, access.phase)
        assertEquals("carol", controller.state.target?.groupIdHex)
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
