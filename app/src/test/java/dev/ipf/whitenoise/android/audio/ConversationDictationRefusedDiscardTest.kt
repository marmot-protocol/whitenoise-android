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

/** The draft can refuse recognized words, as it does behind App Lock. Discard must not drop the only copy of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRefusedDiscardTest : ConversationDictationControllerHarness() {
    private var refused = false
    private var deleted = false

    /** The current recording stays while the draft refuses its words. Discard saves them first and then drops it. */
    @Test
    fun theCurrentRecordingGoesOnlyAfterItsWordsAreSaved() {
        val f = fixture(draft = TextFieldValue(""), allowDraftWrite = { !refused })
        refused = true
        failRecognizedTail(f, send = false)
        assertTrue(f.controller.hasUnrecoveredTranscript)

        f.controller.dismissFailure()

        assertEquals("first", (f.controller.state as ConversationDictationState.Failed).retainedTranscript)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("", f.drafts.getValue(key()).text)

        refused = false
        f.controller.dismissFailure()

        assertDiscarded(f, draft = "first")
    }

    /** The words of a parked recording stood in the edit of a message that is deleted by now. */
    @Test
    fun aParkedRecordingGoesOnlyAfterItsWordsAreSaved() {
        val f = parkedWordsOfADeletedEdit()
        val receipt = { checkNotNull(f.controller.parkedComposerAccess(ACCOUNT, GROUP)) }
        refused = true

        f.controller.discardComposerAudio(receipt())

        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertEquals(0, f.platform.parkedAudioDiscards)
        assertEquals("", f.drafts.getValue(key()).text)

        refused = false
        f.controller.discardComposerAudio(receipt())

        assertDiscarded(f, draft = "first")
    }

    /** The person saw the words in the draft and removed them, so Discard does not bring them back. */
    @Test
    fun wordsThatThePersonRemovedStayRemoved() {
        for (parked in listOf(false, true)) {
            val f = fixture(draft = TextFieldValue(""))
            failRecognizedTail(f, send = false)
            assertEquals("first", f.drafts.getValue(key()).text)
            f.platform.allowAudioParking = parked
            f.edit(key(), TextFieldValue("typed"))
            if (parked) assertTrue(f.controller.settleCurrentFailure())

            f.discardRecording()

            assertDiscarded(f, draft = "typed")
        }
    }

    /** Words that are already in the draft do not keep the recording, whatever the draft says to another write. */
    @Test
    fun savedWordsNeedNoOtherWrite() {
        for (parked in listOf(false, true)) {
            refused = false
            val f = fixture(draft = TextFieldValue(""), allowDraftWrite = { !refused })
            failRecognizedTail(f, send = false)
            f.platform.allowAudioParking = parked
            if (parked) assertTrue(f.controller.settleCurrentFailure())
            refused = true
            val writes = f.writes

            f.discardRecording()

            assertDiscarded(f, draft = "first")
            assertEquals(writes, f.writes)
        }
    }

    /** Discards the recording from the composer, whether it is the current one or was set aside. */
    private fun Fixture.discardRecording() =
        controller.discardComposerAudio(
            controller.parkedComposerAccess(ACCOUNT, GROUP) ?: controller.composerAccess(ACCOUNT, GROUP),
        )

    /** Neither a current nor a parked recording is left, and the draft holds exactly [draft]. */
    private fun assertDiscarded(
        f: Fixture,
        draft: String,
    ) {
        assertEquals(draft, f.drafts.getValue(key()).text)
        assertEquals(ConversationDictationState.Idle, f.controller.state)
        assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
    }

    /** Sets a recording aside whose recognized word went into an open edit, and then deletes the edited message. */
    private fun parkedWordsOfADeletedEdit(): Fixture {
        val edits = ConversationUnsavedEdits(isMessageDeleted = { deleted && it == MESSAGE }) {}
        val f =
            fixture(TextFieldValue(""), mountedEdits = { edits }, allowDraftWrite = { !refused })
        f.platform.allowAudioParking = true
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
        assertTrue(f.controller.settleCurrentFailure())
        deleted = true
        return f
    }

    private companion object {
        const val MESSAGE = "message"
    }
}
