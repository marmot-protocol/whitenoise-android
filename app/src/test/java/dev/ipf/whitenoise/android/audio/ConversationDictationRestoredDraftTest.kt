package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRestoredDraftTest {
    @Test
    fun aQueuedSendKeepsRestoredTextInTheDraft() {
        val fixture = waitingFixture()
        val controller = fixture.controller
        controller.send()
        fixture.restoreEarlierDraft("bob")
        controller.complete(fixture.target)

        fixture.deliverSlotTranscript()

        assertTrue(fixture.sent.isEmpty())
        assertEquals("Restored dictated", fixture.drafts.getValue("bob").text)
    }

    @Test
    fun anExplicitSendAfterPromotionClearsTheDraftReviewHold() {
        val fixture = waitingFixture()
        val controller = fixture.controller
        controller.send()
        fixture.restoreEarlierDraft("bob")
        controller.complete(fixture.target)

        controller.send()
        fixture.deliverSlotTranscript()

        assertEquals(listOf("Restored dictated"), fixture.sent)
    }

    @Test
    fun anExplicitSendOfRecoveredTextClearsTheDraftReviewHold() {
        val fixture = waitingFixture()
        val controller = fixture.controller
        controller.send()
        fixture.restoreEarlierDraft("bob")
        controller.complete(fixture.target)
        val active = controller.state
        fixture.platform.pendingAudio = true
        controller.failWithRetainedCallerAudio(
            requireNotNull(active.sessionId),
            requireNotNull(active.target),
            ConversationDictationFailure.ProviderUnavailable,
            recognizedTranscript = "dictated",
        )

        controller.sendRecognizedText()

        assertEquals(listOf("Restored dictated"), fixture.sent)
    }

    @Test
    fun aPromotedLiveRecordingKeepsItsDraftWhenSilenceChoosesSend() {
        val fixture = waitingFixture()
        val controller = fixture.controller
        fixture.restoreEarlierDraft("bob")
        controller.complete(fixture.target)

        controller.completeAfterSilence(requireNotNull(controller.state.target))
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.requestedDeliveryMode)
        fixture.deliverSlotTranscript()

        assertTrue(fixture.sent.isEmpty())
        assertEquals("Restored dictated", fixture.drafts.getValue("bob").text)
    }

    @Test
    fun restoredTextCanBePastedFromTheQueue() {
        val fixture = waitingFixture()
        val controller = fixture.controller
        fixture.restoreEarlierDraft("bob")
        controller.paste()
        controller.complete(fixture.target)

        fixture.deliverSlotTranscript()

        assertTrue(fixture.sent.isEmpty())
        assertEquals("Restored dictated", fixture.drafts.getValue("bob").text)
    }

    @Test
    fun aSendBesideTheSlotKeepsRestoredTextWhileMembershipIsPending() {
        val membership = CompletableDeferred<ConversationDictationTargetValidation>()
        val fixture = restoreFixture(membership)
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.paste()
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        fixture.deliverSlotTranscript()
        val aside = requireNotNull(controller.asideDeliveries.of(2L))
        assertFalse(aside.completion.dispatch.launched)

        fixture.restoreEarlierDraft("group")
        membership.complete(ConversationDictationTargetValidation.Available)

        assertTrue(fixture.sent.isEmpty())
        assertEquals("Restored dictated", fixture.draft.text)
    }

    /** The earlier Send has left the slot, but its composer can still restore the draft. */
    private fun restoreFixture(membership: CompletableDeferred<ConversationDictationTargetValidation>? = null) =
        DictationFollowUpFixture(
            sendScope = CoroutineScope(Dispatchers.Unconfined),
            membership = membership,
            sendsAfterSilence = true,
        ).apply {
            controller.nextSessionId = 2L
            controller.state = ConversationDictationState.Processing(2L, target)
        }

    /** Another chat occupies the recognizer while the later recording waits. */
    private fun waitingFixture() =
        restoreFixture().apply {
            assertTrue(controller.queueDictation("account", "bob", null))
        }

    /** Writes the recovered draft and notifies the controller just as the composer does. */
    private fun DictationFollowUpFixture.restoreEarlierDraft(group: String) {
        drafts[group] = TextFieldValue("Restored", TextRange(8))
        controller.holdSendsAfterDraftRestored(1L, target.copy(groupIdHex = group))
    }

    /** Supplies the terminal recognizer output for the session in the slot. */
    private fun DictationFollowUpFixture.deliverSlotTranscript() {
        val state = controller.state
        platform.pendingAudio = false
        controller.validateAndDeliverTranscript(
            requireNotNull(state.sessionId),
            requireNotNull(state.target),
            "dictated",
        )
    }
}
