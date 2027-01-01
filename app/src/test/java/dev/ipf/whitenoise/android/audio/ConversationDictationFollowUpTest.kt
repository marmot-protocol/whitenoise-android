package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.translation.TranslationProvider
import dev.ipf.whitenoise.android.translation.TranslationProviderInstallation
import dev.ipf.whitenoise.android.translation.TranslationProviderSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The fixture every test here starts from. */
private typealias Fixture = DictationFollowUpFixture

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationFollowUpTest {
    @Test
    fun followUpRecordsWithoutARecognizerAndUsesTheDraftAfterFirstDelivery() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        assertEquals(1, fixture.platform.captures)
        assertEquals(0, fixture.platform.recognizers)

        controller.paste()
        fixture.draft = TextFieldValue("First part", TextRange(0))
        controller.complete(fixture.target)

        assertEquals(1, fixture.platform.recognizers)
        val capturedDraft = requireNotNull(controller.state.target).capturedDraft
        assertEquals(TextRange(0), capturedDraft.selection)
        assertEquals("First part", capturedDraft.text)
        assertNull(controller.followUp.pending)
    }

    @Test
    fun cancelWaitsForNativeClosureBeforeAReplacementRecorderOpens() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        controller.cancel()

        assertFalse(controller.continueDictation())
        assertEquals(1, fixture.platform.captures)

        fixture.platform.discardedCaptureClosed()
        assertTrue(controller.continueDictation())
        assertEquals(2, fixture.platform.captures)
        assertTrue(controller.completionActionsEnabled)
    }

    @Test
    fun cancelDiscardsFollowUpWhilePreservingFailedPredecessor() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        val failed = ConversationDictationState.Failed(1L, fixture.target, ConversationDictationFailure.TimedOut)
        controller.state = failed

        controller.cancel()

        assertSame(failed, controller.state)
        assertNull(controller.followUp.pending)
        assertEquals(0, fixture.platform.recognizers)
    }

    @Test
    fun anotherChatRecordsWhileTheFirstIsTranscribedAndLandsInItsOwnDraft() {
        val fixture = Fixture()
        val controller = fixture.controller
        fixture.drafts["bob"] = TextFieldValue("Hi Bob ", TextRange(7))

        assertTrue(controller.canQueueDictation("account", "bob"))
        assertTrue(controller.queueDictation("account", "bob", "reply-to-bob"))
        assertTrue(controller.followUpRecordingFor("account", "bob"))
        assertFalse(controller.followUpRecordingFor("account", "group"))
        assertEquals(0, fixture.platform.recognizers)

        controller.send()
        controller.complete(fixture.target)

        val promoted = requireNotNull(controller.state.target)
        assertEquals("bob", promoted.groupIdHex)
        assertEquals("Hi Bob ", promoted.capturedDraft.text)
        assertEquals("reply-to-bob", promoted.replyToMessageIdHex)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.requestedDeliveryMode)
        assertEquals(listOf(2L), fixture.platform.adopted)
        assertEquals(1, fixture.platform.recognizers)
    }

    @Test
    fun recordingsFromSeveralChatsArePromotedInTheOrderTheyWereMade() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        // One microphone: the next chat waits until this recording has been finished.
        assertFalse(controller.canQueueDictation("account", "carol"))
        controller.send()
        assertTrue(controller.queueDictation("account", "carol", null))
        controller.paste()
        assertTrue(controller.continueDictation())
        controller.paste()
        assertEquals(listOf("bob", "carol", "group"), controller.followUp.queue.map { it.target.groupIdHex })

        controller.complete(fixture.target)
        assertEquals("bob", controller.state.target?.groupIdHex)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, controller.requestedDeliveryMode)

        controller.complete(requireNotNull(controller.state.target))
        assertEquals("carol", controller.state.target?.groupIdHex)
        assertEquals(ConversationDictationDeliveryMode.PasteIntoDraft, controller.requestedDeliveryMode)

        controller.complete(requireNotNull(controller.state.target))
        assertEquals("group", controller.state.target?.groupIdHex)
        assertEquals(listOf(2L, 3L, 4L), fixture.platform.adopted)
        assertTrue(controller.followUp.queue.isEmpty())
    }

    /** A full buffer or a lost microphone ends a waiting recording; it must not look open until its turn comes. */
    @Test
    fun aWaitingRecordingWhoseRecorderStoppedIsSealedAndStillRecognized() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        assertTrue(controller.followUpRecordingFor("account", "bob"))

        val recorderStopped = fixture.platform.captureClosed.getValue(2L)
        recorderStopped()

        assertFalse(controller.followUpRecordingFor("account", "bob"))
        val waiting = controller.followUp.queue.single()
        assertEquals(ConversationDictationFollowUpOwner.Phase.Sealed, waiting.phase)
        assertTrue("the next recording may start", controller.canQueueDictation("account", "carol"))
        controller.complete(fixture.target)
        assertEquals("bob", controller.state.target?.groupIdHex)
        assertEquals(listOf(2L), fixture.platform.adopted)
        assertTrue(controller.finishRequested)
    }

    /** Leaving the chat closes its edit. A take still open for it would go on recording and Send after a pause. */
    @Test
    fun aRecordingStillOpenWhenItsEditClosesIsSealedForTheDraft() {
        val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined), sendsAfterSilence = true)
        val controller = fixture.controller
        fixture.drafts["bob"] = TextFieldValue("Unsent ", TextRange(7))
        assertTrue(controller.queueDictation("account", "bob", null, editingMessageId = "edited"))

        controller.endMessageEditDictation("account", "bob", "edited", endedByUser = false)

        assertEquals(listOf(2L), fixture.platform.finished)
        assertFalse(controller.followUpRecordingFor("account", "bob"))
        controller.complete(fixture.target)
        val promoted = requireNotNull(controller.state.target)
        assertNull(promoted.editingMessageId)
        assertTrue(controller.finishRequested)
        assertFalse(controller.foregroundMicrophoneRequired)
        assertEquals(ConversationDictationDeliveryMode.PasteIntoDraft, controller.requestedDeliveryMode)
        controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), promoted, "dictated")
        assertEquals("Unsent dictated", fixture.drafts["bob"]?.text)
        assertTrue(fixture.sent.isEmpty())
    }

    /** The end of a recorder that was finished by hand changes nothing about the chosen delivery. */
    @Test
    fun aRecorderThatClosesAfterSendKeepsTheSend() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()

        val recorderStopped = fixture.platform.captureClosed.getValue(2L)
        recorderStopped()

        val waiting = controller.followUp.queue.single()
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, waiting.mode)
    }

    /** A waiting reply that is deleted loses only its reply; the speech still reaches that chat's draft. */
    @Test
    fun aWaitingReplyWhoseMessageIsGoneIsRecognizedIntoTheDraft() {
        ConversationDictationDeliveryMode.entries.forEach { mode ->
            val fixture = Fixture()
            val controller = fixture.controller
            assertTrue(controller.queueDictation("account", "bob", "gone"))
            if (mode == ConversationDictationDeliveryMode.SendOnFinish) controller.send() else controller.paste()
            fixture.lostReplies += "gone"

            controller.complete(fixture.target)

            val promoted = requireNotNull(controller.state.target)
            assertEquals("bob", promoted.groupIdHex)
            assertNull(promoted.replyToMessageIdHex)
            assertEquals(listOf(2L), fixture.platform.adopted)
            assertTrue(fixture.platform.discarded.isEmpty())
            // Without its reply this is not the message that the person meant to send, now or with a later Send.
            assertTrue(controller.followUpSendBlocked(requireNotNull(controller.state.sessionId)))
        }
    }

    @Test
    fun theQueueIsBounded() {
        val fixture = Fixture()
        val controller = fixture.controller
        repeat(ConversationDictationFollowUpOwner.MAX_QUEUED) { index ->
            assertTrue(controller.queueDictation("account", "chat$index", null))
            controller.paste()
        }
        assertFalse(controller.canQueueDictation("account", "another"))
        assertFalse(controller.queueDictation("account", "another", null))
    }

    @Test
    fun anUndeliveredDictationBlocksOnlyAQueuedSendInItsOwnChat() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()
        assertTrue(controller.queueDictation("account", "group", null))
        controller.send()

        controller.cancelSession()
        assertEquals("bob", controller.state.target?.groupIdHex)
        assertFalse(controller.followUpSendBlocked(requireNotNull(controller.state.sessionId)))

        controller.complete(requireNotNull(controller.state.target))
        assertEquals("group", controller.state.target?.groupIdHex)
        assertTrue(controller.followUpSendBlocked(requireNotNull(controller.state.sessionId)))
    }

    @Test
    fun aDeliveredSendConsumesTheReplyOnlyInItsOwnChat() {
        val fixture = Fixture()
        val controller = fixture.controller
        controller.state = ConversationDictationState.Processing(1L, fixture.target.copy(replyToMessageIdHex = "a1"))
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        assertTrue(controller.continueDictation())
        controller.paste()
        assertTrue(controller.queueDictation("account", "bob", "b1"))
        controller.paste()

        controller.complete(requireNotNull(controller.state.target))
        assertEquals("group", controller.state.target?.groupIdHex)
        assertNull(controller.state.target?.replyToMessageIdHex)
        controller.complete(requireNotNull(controller.state.target))
        assertEquals("bob", controller.state.target?.groupIdHex)
        assertEquals("b1", controller.state.target?.replyToMessageIdHex)
    }

    @Test
    fun continuingInTheActiveChatAndQueueingANewReplyKeepTheirDestinations() {
        val fixture = Fixture()
        val controller = fixture.controller
        val first = fixture.target.copy(replyToMessageIdHex = "a1")
        controller.state = ConversationDictationState.Processing(1L, first)
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        assertTrue(controller.queueDictation("account", "bob", "b1"))
        controller.paste()
        assertTrue(controller.continueDictation())
        controller.paste()

        controller.complete(first)
        assertEquals("bob", controller.state.target?.groupIdHex)
        assertTrue(controller.queueDictation("account", "group", "a2"))
        controller.paste()
        controller.complete(requireNotNull(controller.state.target))
        assertEquals("group", controller.state.target?.groupIdHex)
        assertNull(controller.state.target?.replyToMessageIdHex)
        controller.complete(requireNotNull(controller.state.target))
        assertEquals("a2", controller.state.target?.replyToMessageIdHex)
    }

    @Test
    fun removingAChatDropsOnlyItsWaitingRecordings() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.paste()
        assertTrue(controller.queueDictation("account", "carol", null))
        controller.paste()

        fixture.removed += "bob"
        controller.onTargetRemoved("account", "bob")

        assertEquals(listOf("carol"), controller.followUp.queue.map { it.target.groupIdHex })
        assertEquals(listOf(2L), fixture.platform.discarded)
        fixture.platform.discardedCaptureClosed()
        controller.complete(fixture.target)
        assertEquals("carol", controller.state.target?.groupIdHex)
    }

    @Test
    fun removingTheDrainingChatDoesNotDropLaterRecordingsForAnotherChat() {
        val fixture = Fixture()
        val controller = fixture.controller
        repeat(2) {
            assertTrue(controller.queueDictation("account", "bob", null))
            controller.paste()
        }
        fixture.failedDraftReads += "bob"

        controller.onTargetRemoved("account", "group")

        assertEquals("bob", controller.state.target?.groupIdHex)
        assertEquals(listOf(2L), fixture.platform.discarded)
        assertEquals(listOf(3L), fixture.platform.adopted)
    }

    @Test
    fun anUnavailableChatCannotQueue() {
        val fixture = Fixture()
        fixture.removed += "bob"
        assertFalse(fixture.controller.canQueueDictation("account", "bob"))
        assertFalse(fixture.controller.queueDictation("account", "bob", null))
    }

    /** The new recording uses the updated provider and the original recording keeps its snapshot. */
    @Test
    fun continueUsesTheProviderInstallationAtTheNewGesture() {
        val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined))
        val controller = fixture.controller
        val selection = TranslationProviderSelection(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR, 1L)
        val installation = TranslationProviderInstallation(1L, 1L, 23L, true)
        val prior = ConversationDictationTranslationProvider(selection, installation)
        val current = prior.copy(installation = installation.copy(lastUpdateTime = 2L))
        val originalChoice = ConversationDictationTranslationChoice("de", provider = prior)
        val refreshedChoice = originalChoice.copy(provider = current)
        val original = fixture.target.copy(outgoingTranslation = originalChoice)
        val calls = mutableListOf<String>()
        controller.state = ConversationDictationState.Processing(1L, original)
        controller.followUp.captureTranslationProvider = { current }
        controller.composerTranslationBinding =
            ConversationDictationTranslationBinding(ConversationDictationKey.from("account", "group")) {
                ConversationDictationTranslation(refreshedChoice, { 1L }) { source ->
                    calls += source
                    "Translated"
                }
            }

        assertTrue(controller.continueDictation())
        assertEquals(originalChoice, controller.state.target?.outgoingTranslation)
        controller.send()
        controller.complete(original)
        val promoted = requireNotNull(controller.state.target)
        assertEquals(refreshedChoice, promoted.outgoingTranslation)
        controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), promoted, "New take")

        assertEquals(listOf("New take"), calls)
        assertEquals(listOf("Translated"), fixture.sent)
    }

    /** A translation edited after the recording was queued keeps its words in that chat's draft instead of sending. */
    @Test
    fun aTranslationEditedAfterQueueingKeepsTheWordsInItsOwnDraft() {
        for (editedSince in listOf(true, false)) {
            val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined))
            val controller = fixture.controller
            fixture.drafts["bob"] = TextFieldValue("Original", TextRange(8))
            val choice = ConversationDictationTranslationChoice("de")
            assertTrue(controller.queueDictation("account", "bob", null, choice))
            if (editedSince) controller.keepQueuedWordsInDraft("account", "bob")
            controller.keepQueuedWordsInDraft("account", "carol")
            controller.send()
            controller.complete(fixture.target)

            val promoted = requireNotNull(controller.state.target)
            assertEquals("bob", promoted.groupIdHex)
            controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), promoted, "dictated")

            assertEquals(if (editedSince) emptyList() else listOf("de: Original dictated"), fixture.sent)
            if (editedSince) assertEquals("Original dictated", fixture.drafts["bob"]?.text)
        }
    }

    @Test
    fun appLockChangeWhileWaitingKeepsQueuedTranslationInItsDraft() {
        for (lockChanged in listOf(false, true)) {
            val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined))
            val controller = fixture.controller
            fixture.drafts["bob"] = TextFieldValue("Original", TextRange(8))
            val choice = ConversationDictationTranslationChoice("de")
            assertTrue(controller.queueDictation("account", "bob", null, choice))
            controller.send()
            val sendOnFinish = ConversationDictationDeliveryMode.SendOnFinish
            val waiting = controller.followUp.queue.single()
            assertEquals(sendOnFinish, waiting.mode)
            if (lockChanged) fixture.translationLockGeneration = 1L
            controller.complete(fixture.target)

            val promoted = requireNotNull(controller.state.target)
            assertEquals("bob", promoted.groupIdHex)
            assertEquals(sendOnFinish, controller.requestedDeliveryMode)
            controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), promoted, "dictated")

            assertEquals(if (lockChanged) emptyList() else listOf("Original dictated"), fixture.translatedSources)
            assertEquals(if (lockChanged) emptyList() else listOf("de: Original dictated"), fixture.sent)
            if (lockChanged) assertEquals("Original dictated", fixture.drafts["bob"]?.text)
        }
    }

    /** The same holds for a recording queued with Translate off, and for one that continues it. */
    @Test
    fun aTranslationTurnedOnAndEditedAfterQueueingKeepsTheWordsInItsOwnDraft() {
        for (editedSince in listOf(true, false)) {
            val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined))
            val controller = fixture.controller
            fixture.drafts["bob"] = TextFieldValue("Original", TextRange(8))
            assertTrue(controller.queueDictation("account", "bob", null))
            controller.send()
            controller.noteOriginTranslationChoiceInvalidated("account", "bob")
            if (editedSince) controller.keepQueuedWordsInDraft("account", "bob")
            controller.complete(fixture.target)

            val promoted = requireNotNull(controller.state.target)
            assertEquals(editedSince, promoted.waitsForTranslationChoice)
            assertEquals(editedSince, promoted.restartChoice?.edited == true)
            fixture.draftWrites.clear()
            controller.validateAndDeliverTranscript(requireNotNull(controller.state.sessionId), promoted, "dictated")

            assertEquals(if (editedSince) emptyList() else listOf("Original dictated"), fixture.sent)
            if (editedSince) assertEquals(listOf("bob" to "Original dictated"), fixture.draftWrites)
        }
    }

    @Test
    fun aHeldGestureFollowsItsRecordingThroughPromotion() {
        val fixture = Fixture()
        val controller = fixture.controller
        assertTrue(controller.queueDictation("account", "bob", null))
        val gesture = controller.gestureSessionId
        assertEquals(2L, gesture)

        controller.complete(fixture.target)

        assertEquals("bob", controller.state.target?.groupIdHex)
        assertEquals(gesture, controller.gestureSessionId)
        assertTrue(controller.captureInProgress)
    }

    /** A recording for another chat is transcribed and sent while the first chat's send is still being prepared. */
    @Test
    fun aRecordingForAnotherChatIsTranscribedWhileTheFirstSendIsHeld() {
        val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined), holdsSends = true)
        val controller = fixture.controller
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()
        fixture.platform.pendingAudio = false

        controller.validateAndDeliverTranscript(1L, fixture.target, "first")

        assertEquals(listOf("group"), fixture.held.map { it.first.groupIdHex })
        assertEquals("a recognizer for the second chat", 1, fixture.platform.recognizers)
        val second = requireNotNull(controller.state.target)
        assertEquals("bob", second.groupIdHex)
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(2L, second, "second")
        fixture.endSend("bob")
        assertEquals(listOf("second"), fixture.sent)

        fixture.endSend("group")
        assertEquals(listOf("second", "first"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }

    /** A first send that ends as not confirmed does not hold the recording that waits for another chat. */
    @Test
    fun anUnconfirmedFirstSendDoesNotHoldTheRecordingOfAnotherChat() {
        val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined), holdsSends = true)
        val controller = fixture.controller
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")

        fixture.endSend("group", HeldSendEnd.Unconfirmed)

        assertEquals("a recognizer for the second chat", 1, fixture.platform.recognizers)
        val second = requireNotNull(controller.state.target)
        assertEquals("bob", second.groupIdHex)
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(2L, second, "second")
        fixture.endSend("bob")
        assertEquals(listOf("first", "second"), fixture.sent)

        // With nothing left to transcribe, the first chat's notice takes the controls.
        val unconfirmed = controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.DeliveryUnknown, unconfirmed.reason)
        assertEquals("group", unconfirmed.target.groupIdHex)
    }

    /** Two recordings for one chat arrive in the order they were spoken, also while another chat's goes ahead. */
    @Test
    fun twoRecordingsForOneChatArriveInOrderWhileAnotherChatGoesAhead() {
        val fixture = Fixture(sendScope = CoroutineScope(Dispatchers.Unconfined), holdsSends = true)
        val controller = fixture.controller
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        assertTrue(controller.continueDictation())
        controller.send()
        assertTrue(controller.queueDictation("account", "bob", null))
        controller.send()
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")

        // The second chat does not wait for the first send, the first chat's second recording does.
        assertEquals(listOf(3L), fixture.platform.adopted)
        val other = requireNotNull(controller.state.target)
        assertEquals("bob", other.groupIdHex)
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(3L, other, "third")
        assertEquals(listOf(3L), fixture.platform.adopted)

        fixture.endSend("group")
        assertEquals(listOf(3L, 2L), fixture.platform.adopted)
        val later = requireNotNull(controller.state.target)
        assertEquals("group", later.groupIdHex)
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(2L, later, "second")
        fixture.endSend("group")
        fixture.endSend("bob")

        assertEquals(listOf("first", "second", "third"), fixture.sent)
        assertEquals(ConversationDictationState.Idle, controller.state)
    }
}
