package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The card keeps offering Discard while Retry recognizes the kept recording again. That Discard ends the Retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationOfferedDiscardTest : ConversationDictationControllerHarness() {
    private var refused = false
    private var deleted = false

    /** Every state of a Retry ends at once, and an answer that comes later changes nothing. */
    @Test
    fun discardEndsARetryInEveryState() {
        val stages =
            mapOf<Class<out ConversationDictationState>, ConversationDictationRecognitionListener.() -> Unit>(
                ConversationDictationState.Starting::class.java to {},
                ConversationDictationState.Listening::class.java to { onReady() },
                ConversationDictationState.Processing::class.java to { onEndOfSpeech() },
            )
        for ((stage, reach) in stages) {
            val f = fixture(draft = TextFieldValue(""))
            failRecognizedTail(f, send = false)
            f.retryFromTheCard()
            val listener = f.platform.listener
            listener.reach()
            assertEquals(stage, f.controller.state.javaClass)
            assertTrue(f.controller.recoveryHandedToComposer)

            f.controller.discardOfferedRecording()
            assertEquals(stage.simpleName, ConversationDictationState.Idle, f.controller.state)
            listener.onResult("late")
            f.scheduler.advanceBy(500L)

            assertEquals(stage.simpleName, ConversationDictationState.Idle, f.controller.state)
            assertEquals(stage.simpleName, "first", f.drafts.getValue(key()).text)
        }
    }

    /** The message was deleted during the Retry, so its recognized words move to the chat's draft first. */
    @Test
    fun wordsForADeletedMessageReachTheDraftBeforeTheRetryEnds() {
        val f = retryOfADeletedEdit()

        f.controller.discardOfferedRecording()

        assertEquals("first", f.drafts.getValue(key()).text)
        assertEquals(ConversationDictationState.Idle, f.controller.state)
    }

    /** If the draft refuses those words, as it does behind App Lock, the recording stays until it takes them. */
    @Test
    fun wordsThatTheDraftRefusesKeepTheRecording() {
        val f = retryOfADeletedEdit()
        refused = true

        f.controller.discardOfferedRecording()

        assertEquals("first", (f.controller.state as ConversationDictationState.Failed).retainedTranscript)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("", f.drafts.getValue(key()).text)

        refused = false
        f.controller.dismissFailure()

        assertEquals("first", f.drafts.getValue(key()).text)
        assertEquals(ConversationDictationState.Idle, f.controller.state)
        assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
    }

    /** Retry on the card, until its recognition request runs. */
    private fun Fixture.retryFromTheCard() {
        assertTrue(controller.recoveryHandedToComposer)
        controller.retry()
        scheduler.advanceBy(500L)
    }

    /** Retries a recording whose recognized word stands in an open edit, and then deletes the edited message. */
    private fun retryOfADeletedEdit(): Fixture {
        val edits = ConversationUnsavedEdits(isMessageDeleted = { deleted && it == MESSAGE }) {}
        val f = fixture(TextFieldValue(""), mountedEdits = { edits }, allowDraftWrite = { !refused })
        f.platform.pendingCallerAudio = true
        edits.messageId = MESSAGE
        val composer = ComposerTextState(TextFieldValue(""), unsavedEdits = edits)
        composer.beginEdit(MESSAGE, "Hello world")
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, composer.valueState.value, editingMessageId = MESSAGE))
        f.platform.listener.onReady()
        f.controller.paste()
        f.platform.listener.onResult("first")
        f.scheduler.advanceBy(500L)
        f.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        f.retryFromTheCard()
        assertFalse(f.controller.state is ConversationDictationState.Failed)
        deleted = true
        return f
    }

    private companion object {
        const val MESSAGE = "message"
    }
}
