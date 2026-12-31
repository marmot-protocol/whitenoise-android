package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerDictationHold
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    private fun fixture(holdsMembership: Boolean = false) = heldSendFixture(membership.takeIf { holdsMembership })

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
     * A translation that was edited by hand during the membership check turns the Send beside the slot into a Paste.
     * Its words are in the draft before the chat's own Send is free again, and are not written a second time when the
     * Send is back in the slot.
     */
    @Test
    fun anEditedTranslationPutsTheWordsIntoTheDraftBeforeSendIsFree() {
        val fixture = fixture(holdsMembership = true)
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        fixture.editedTranslations += "group"

        membership.complete(ConversationDictationTargetValidation.Available)

        assertEquals("first", fixture.drafts["group"]?.text)
        assertFalse(ComposerDictationHold(controller, "account", "group").send())
        assertTrue(fixture.sent.isEmpty())
        fixture.deliverSlot("second")
        assertEquals(listOf("second"), fixture.sent)
        assertEquals("first", fixture.drafts["group"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /** A Dictate whose recorder does not open behind a Send that came back is not reported as a start. */
    @Test
    fun aDictateWhoseRecorderDoesNotOpenIsNotReportedAsAStart() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        val bob = requireNotNull(controller.state.target)
        fixture.platform.parksAudio = true
        controller.fail(requireNotNull(controller.state.sessionId), bob, ConversationDictationFailure.Network)
        fixture.platform.refusesFollowUp = true

        val access = controller.requestFreshComposerStart("account", "carol", TextFieldValue(), null)

        assertFalse(access.phase == ConversationDictationComposerPhase.Ready)
        assertTrue(controller.followUp.queue.isEmpty())
        assertEquals(1L, controller.state.sessionId)
        fixture.endSend("group")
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
        assertTrue("while the message is on its way", ComposerDictationHold(controller, "account", "group").send())
        assertFalse("another chat is free", ComposerDictationHold(controller, "account", "carol").send())

        fixture.endSend("group", HeldSendEnd.Unconfirmed)

        assertEquals("bob", controller.state.target?.groupIdHex)
        assertTrue("until the warning was shown", ComposerDictationHold(controller, "account", "group").send())
        assertFalse("the emoji picker sends nothing", ComposerDictationHold(controller, "account", "group").owned())
        fixture.deliverSlot("second")
        val warning = controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.DeliveryUnknown, warning.reason)
        assertEquals("group", warning.target.groupIdHex)
        assertTrue("while the warning shows", ComposerDictationHold(controller, "account", "group").send())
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
        assertFalse(ComposerDictationHold(controller, "account", "group").send())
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

    /**
     * A Dictate from the composer of a chat whose Send is beside the slot does not open the microphone either, also
     * while another chat's finished recording is transcribed, when the composer would queue the recording.
     */
    @Test
    fun aComposerDictateForAChatWhoseSendIsBesideTheSlotIsNotQueued() {
        val fixture = fixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        controller.send()
        assertTrue(controller.finishRequested)
        assertFalse(controller.foregroundMicrophoneRequired)
        val captures = fixture.platform.captures

        assertFalse(controller.queueDictation("account", "group", null))

        assertEquals(captures, fixture.platform.captures)
        assertTrue(controller.followUp.queue.isEmpty())
        assertTrue("another chat may still queue", controller.canQueueDictation("account", "carol"))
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
