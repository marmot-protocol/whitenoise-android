package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.composer.requiresComposerCompletion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A Send whose words are ready leaves the session slot to a recording that waits for another chat, goes on beside the
 * slot and comes back when the slot is free. These cases hold each step of that at the point where it could lose or
 * repeat a message, or deliver two messages of one chat out of order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationAsideDeliveryTest {
    /** The answer every membership check waits for in the cases that hold it. */
    private val membership = CompletableDeferred<ConversationDictationTargetValidation>()

    /** A fixture whose sends are held, with Send chosen for the first dictation. */
    private fun fixture(holdsMembership: Boolean = false): DictationFollowUpFixture =
        DictationFollowUpFixture(
            sendScope = CoroutineScope(Dispatchers.Unconfined),
            holdsSends = true,
            membership = membership.takeIf { holdsMembership },
        ).also {
            it.controller.completion.intent
                .choose(ConversationDictationDeliveryMode.SendOnFinish)
        }

    /** Queues a recording for chat "bob", finishes it with Send, and lets the first dictation reach its own Send. */
    private fun DictationFollowUpFixture.firstSendMakesWayForBob() {
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()
        platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, target, "first")
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        assertEquals("bob", controller.state.target?.groupIdHex)
    }

    /** Transcribes the recording in the slot as [words] and lets its Send end. */
    private fun DictationFollowUpFixture.deliverSlot(
        words: String,
        end: HeldSendEnd = HeldSendEnd.Pending,
    ) {
        val target = requireNotNull(controller.state.target)
        platform.pendingAudio = false
        controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), target, words)
        endSend(target.groupIdHex, end)
    }

    /** A Send that is already held when another chat's recording starts makes way for it as well. */
    @Test
    fun aHeldSendMakesWayForARecordingThatStartsLater() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")
        assertTrue(controller.asideDeliveries.all.isEmpty())

        assertTrue(controller.queueDictation("account", "bob", null))

        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        assertEquals("bob", controller.state.target?.groupIdHex)
        assertTrue(controller.captureInProgress)
        assertEquals(1, fixture.platform.recognizers)
    }

    /** A recording for the same chat never overtakes the Send before it. */
    @Test
    fun aRecordingForTheSameChatWaitsForTheSendBeforeIt() {
        val fixture = fixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        controller.send()
        fixture.platform.pendingAudio = false

        controller.validateAndDeliverTranscript(1L, fixture.target, "first")

        assertTrue(controller.asideDeliveries.all.isEmpty())
        assertEquals(1L, controller.state.sessionId)
        assertEquals(0, fixture.platform.recognizers)
    }

    /** A membership check that takes long does not hold another chat's recording, and its Send starts where it is. */
    @Test
    fun aHeldMembershipCheckMakesWayAndItsSendStartsBesideTheSlot() {
        val fixture = fixture(holdsMembership = true)
        fixture.firstSendMakesWayForBob()
        assertEquals(1, fixture.platform.recognizers)
        assertTrue(fixture.held.isEmpty())

        membership.complete(ConversationDictationTargetValidation.Available)

        assertEquals(listOf("group"), fixture.held.map { it.first.groupIdHex })
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
        assertTrue(
            fixture.controller.asideDeliveries.all
                .isEmpty(),
        )
        assertEquals(
            "bob",
            fixture.controller.state.target
                ?.groupIdHex,
        )
    }

    /** A chat that the membership check reports as gone sends nothing and keeps the words readable. */
    @Test
    fun aMembershipCheckThatFailsBesideTheSlotSendsNothing() {
        val fixture = fixture(holdsMembership = true)
        fixture.firstSendMakesWayForBob()

        membership.complete(ConversationDictationTargetValidation.Indeterminate)

        // The words reach the draft at once, the reason is shown when the slot is free.
        assertEquals("first", fixture.drafts["group"]?.text)
        assertNotNull(
            fixture.controller.asideDeliveries.all
                .single()
                .resume,
        )
        assertTrue(fixture.held.isEmpty())
    }

    /** A refused Send beside the slot gives its words back at once, and ends in the slot without sending. */
    @Test
    fun aRefusedSendBesideTheSlotKeepsItsWordsAndSendsNothing() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()

        fixture.endSend("group", HeldSendEnd.Refused)

        assertEquals("first", fixture.drafts["group"]?.text)
        assertEquals("bob", controller.state.target?.groupIdHex)
        fixture.deliverSlot("second")
        assertEquals(listOf("second"), fixture.sent)
        assertEquals("first", fixture.drafts["group"]?.text)
        assertTrue(controller.asideDeliveries.all.isEmpty())
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /** After a Send that did not arrive, a later Send for the same chat keeps its words for review. */
    @Test
    fun aLaterSendForTheChatOfARefusedSendKeepsItsWordsForReview() {
        val fixture = fixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        controller.send()
        fixture.firstSendMakesWayForBob()
        fixture.endSend("group", HeldSendEnd.Refused)

        fixture.deliverSlot("third")

        // The refused Send ended in the slot, and only then the chat's second recording took it.
        assertEquals(2L, controller.state.sessionId)
        val later = requireNotNull(controller.state.target)
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(2L, later, "second")
        assertEquals(listOf("third"), fixture.sent)
        assertTrue(fixture.held.isEmpty())
        assertEquals("first second", fixture.drafts["group"]?.text)
    }

    /** A Send that comes back to the slot is an ordinary Send again: Paste takes it back before its handover. */
    @Test
    fun aSendThatComesBackCanStillBeTakenBackWithPaste() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        fixture.deliverSlot("second")
        assertEquals(1L, controller.state.sessionId)
        assertTrue(controller.asideDeliveries.all.isEmpty())
        assertTrue(controller.hasDurableSession)

        controller.paste()

        assertEquals(listOf("second"), fixture.sent)
        assertEquals("first", fixture.drafts["group"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /** A foreground service that cannot start again does not fail the Send that came back. */
    @Test
    fun aSendThatComesBackGoesOnWithoutTheForegroundService() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        fixture.serviceStarts = false

        fixture.deliverSlot("second")

        assertEquals(1L, controller.state.sessionId)
        assertTrue(controller.state is ConversationDictationState.Processing)
        assertFalse(controller.hasDurableSession)
        fixture.endSend("group")
        assertEquals(listOf("second", "first"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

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
        val fixture = fixture()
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
        val fixture = fixture()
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
        val fixture = fixture()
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
     * A Send that comes back while the cancelled recorder before it is still closing gets the foreground service once
     * that recorder is closed, so the app can go to the background while the membership check is still open.
     */
    @Test
    fun aSendThatComesBackWhileARecorderClosesKeepsTheServiceInTheBackground() {
        val fixture = fixture(holdsMembership = true)
        val controller = fixture.controller
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")
        assertTrue(controller.queueDictation("account", "bob", null))
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        fixture.platform.holdsSessionCaptureClosure = true

        controller.cancel()
        assertEquals(1L, controller.state.sessionId)
        val closingToken = controller.notificationSessionToken
        fixture.platform.sessionCaptureClosed()

        assertTrue(controller.hasDurableSession)
        assertFalse(closingToken == controller.notificationSessionToken)
        controller.onAppBackgrounded()
        assertTrue(controller.state is ConversationDictationState.Processing)
        membership.complete(ConversationDictationTargetValidation.Available)
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /** A Send that came back and ends before the cancelled recorder is closed asks for no service of its own. */
    @Test
    fun aSendThatEndsWhileARecorderClosesStartsNoService() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")
        assertTrue(controller.queueDictation("account", "bob", null))
        fixture.platform.holdsSessionCaptureClosure = true
        controller.cancel()
        val recorderClosed = fixture.platform.sessionCaptureClosed
        fixture.platform.holdsSessionCaptureClosure = false
        val requests = fixture.serviceStartRequests

        fixture.endSend("group")
        assertEquals(ConversationDictationState.Idle, controller.state)
        recorderClosed()

        assertEquals(requests, fixture.serviceStartRequests)
        assertFalse(controller.hasDurableSession)
        assertEquals(listOf("first"), fixture.sent)
    }

    /** Losing the chat stops its Send beside the slot. The words stay readable and nothing is sent. */
    @Test
    fun losingTheChatStopsItsSendBesideTheSlot() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()

        fixture.removed += "group"
        controller.onTargetRemoved("account", "group")
        fixture.deliverSlot("second")

        assertEquals(listOf("second"), fixture.sent)
        val failed = controller.state as ConversationDictationState.Failed
        assertEquals("group", failed.target.groupIdHex)
        assertEquals("first", failed.retainedTranscript)
        assertTrue(controller.draftTargetRemoved)
    }

    /** An account that becomes unavailable ends its Send beside the slot with its dictation in the slot. */
    @Test
    fun anUnavailableAccountEndsItsSendBesideTheSlot() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()

        controller.onAccountUnavailable("account")

        assertTrue(controller.asideDeliveries.all.isEmpty())
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertTrue(fixture.sent.isEmpty())
        assertFalse(controller.holdsDictationFor("account", "group"))
    }

    /** A reply that changed in the composer before the Send took its draft stops that Send beside the slot. */
    @Test
    fun aReplyChangedDuringTheMembershipCheckStopsTheSendBesideTheSlot() {
        val fixture = fixture(holdsMembership = true)
        fixture.firstSendMakesWayForBob()
        assertTrue(fixture.controller.holdsDictationFor("account", "group"))

        fixture.controller.noteMountedOriginDetaching("account", "group", "another-message", null)
        membership.complete(ConversationDictationTargetValidation.Available)

        assertTrue(fixture.held.isEmpty())
        assertTrue(fixture.sent.isEmpty())
        assertEquals("first", fixture.drafts["group"]?.text)
    }

    /** A refusal that was decided beside the slot stays one when the reply is shown again before the slot is free. */
    @Test
    fun aSendRefusedBesideTheSlotStaysRefusedWhenItsReplyIsShownAgain() {
        val fixture = fixture(holdsMembership = true)
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        fixture.replyShown = false
        membership.complete(ConversationDictationTargetValidation.Available)
        assertEquals("first", fixture.drafts["group"]?.text)

        fixture.replyShown = true
        fixture.deliverSlot("second")

        assertEquals(listOf("second"), fixture.sent)
        assertTrue(fixture.held.isEmpty())
        assertEquals("first", fixture.drafts["group"]?.text)
        assertTrue(controller.asideDeliveries.all.isEmpty())
    }

    /** A Send that silence chose stays in the slot during its membership check, where App Lock still stops it. */
    @Test
    fun anAutomaticSendStaysInTheSlotWhereAppLockStopsIt() {
        val fixture =
            DictationFollowUpFixture(CoroutineScope(Dispatchers.Unconfined), holdsSends = true, membership = membership)
        val controller = fixture.controller
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish, automatic = true)
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")
        assertTrue(controller.asideDeliveries.all.isEmpty())
        assertEquals(1L, controller.state.sessionId)

        controller.onAppLocked()
        membership.complete(ConversationDictationTargetValidation.Available)

        assertTrue(fixture.held.isEmpty())
        assertTrue(fixture.sent.isEmpty())
        assertEquals("first", (controller.state as? ConversationDictationState.Failed)?.retainedTranscript)
    }

    /** A message that arrives while a failed recording holds the slot lets its chat's next recording take the slot. */
    @Test
    fun aRecordingBehindAFinishedSendTakesTheSlotFromAFailedRecording() {
        val fixture = fixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        controller.send()
        fixture.firstSendMakesWayForBob()
        val bob = requireNotNull(controller.state.target)
        fixture.platform.parksAudio = true
        controller.fail(3L, bob, ConversationDictationFailure.Network)
        assertEquals(3L, (controller.state as? ConversationDictationState.Failed)?.sessionId)

        fixture.endSend("group")

        assertEquals(listOf("first"), fixture.sent)
        assertEquals(2L, controller.state.sessionId)
        assertEquals(listOf(3L), controller.parkedRecoveries.map { it.failure.sessionId })
    }

    /**
     * The chat's own Send waits while its dictated message is beside the slot, and after that message was handed over
     * without a confirmation it waits until the warning was shown: the words are back in the draft by then, and
     * sending them again could deliver the message twice.
     */
    @Test
    fun ordinarySendWaitsForAnUnconfirmedMessageBesideTheSlot() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        assertTrue("while the message is on its way", controller.requiresComposerCompletion("account", "group"))
        assertFalse("another chat is free", controller.requiresComposerCompletion("account", "carol"))

        fixture.endSend("group", HeldSendEnd.Unconfirmed)

        assertEquals("bob", controller.state.target?.groupIdHex)
        assertTrue("until the warning was shown", controller.requiresComposerCompletion("account", "group"))
        fixture.deliverSlot("second")
        val warning = controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.DeliveryUnknown, warning.reason)
        assertEquals("group", warning.target.groupIdHex)
        assertTrue("while the warning shows", controller.requiresComposerCompletion("account", "group"))
        assertEquals("each message is handed over once", listOf("first", "second"), fixture.sent)
    }

    /** A message that was refused beside the slot was never handed over, so its words can be sent by hand at once. */
    @Test
    fun ordinarySendIsFreeAfterARefusalBesideTheSlot() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()

        fixture.endSend("group", HeldSendEnd.Refused)

        assertEquals("bob", controller.state.target?.groupIdHex)
        assertFalse(controller.requiresComposerCompletion("account", "group"))
        assertTrue(fixture.sent.isEmpty())
    }

    /** No new dictation starts for a chat whose earlier message is still on its way beside the slot. */
    @Test
    fun noNewDictationStartsForAChatWhoseSendIsBesideTheSlot() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()

        assertFalse(controller.requestStart("account", "group", fixture.draft))

        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        assertEquals("bob", controller.state.target?.groupIdHex)
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
    }

    /** A Dictate that settles a failed recording, which lets a send come back to the slot, still records at once. */
    @Test
    fun aDictateThatBringsASendBackToTheSlotStillRecords() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        val bob = requireNotNull(controller.state.target)
        val bobSession = requireNotNull(controller.state.sessionId)
        fixture.platform.parksAudio = true
        controller.fail(bobSession, bob, ConversationDictationFailure.Network)
        assertEquals(bobSession, (controller.state as? ConversationDictationState.Failed)?.sessionId)

        val access = controller.requestFreshComposerStart("account", "carol", TextFieldValue(), null)

        assertEquals(ConversationDictationComposerPhase.Ready, access.phase)
        assertEquals(listOf(1L), controller.asideDeliveries.all.map { it.sessionId })
        assertEquals("carol", controller.state.target?.groupIdHex)
        assertTrue(controller.captureInProgress)
        fixture.endSend("group")
        assertEquals(listOf("first"), fixture.sent)
    }
}
