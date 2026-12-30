package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.MutableState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode.PasteIntoDraft
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode.SendOnFinish
import dev.ipf.whitenoise.android.state.AppConversationDictation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Dictation started while editing a sent message only ever fills that edit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationMessageEditTest : ConversationDictationControllerHarness() {
    private var sends = 0
    private var mounted = true
    private lateinit var fixture: Fixture
    private val edits: ConversationUnsavedEdits =
        ConversationUnsavedEdits { fixture.controller.endMessageEditDictation(ACCOUNT, GROUP, it) }
    private val composer = ComposerTextState(DRAFT, unsavedEdits = edits)

    /** Paste inserts at the cursor of the edit, also for a composer that mounts later. */
    @Test
    fun transcriptLandsAtTheEditCursorAndLeavesTheDraftAlone() {
        dictateIntoEdit()
        fixture.controller.paste()
        finish("brave")

        assertEquals("Hello brave world", composer.valueState.value.text)
        assertEquals("the edit survives a new composer", "Hello brave world", edits.messageRevision(MESSAGE)?.text)
        assertDraftUntouched()
        assertEquals(0, fixture.controller.completionRevision(ACCOUNT, GROUP))
    }

    /** A Send that reaches the controller anyway, such as from an old notification, publishes nothing. */
    @Test
    fun sendOnlyFillsTheEdit() {
        dictateIntoEdit()
        assertFalse(fixture.controller.sendOffered)
        fixture.controller.send()
        finish("brave")

        assertEquals("Hello brave world", composer.valueState.value.text)
        assertDraftUntouched()
    }

    /** The finish-after-silence setting may ask to send; an edit still only gets the text. */
    @Test
    fun sendAfterSilenceOnlyFillsTheEdit() {
        dictateIntoEdit(silence = SendOnFinish)
        fixture.platform.capturedSilenceMillis = 3_000L
        fixture.scheduler.advanceBy(3_000L)
        fixture.platform.pendingCallerAudio = false
        finish("brave")

        assertEquals("Hello brave world", composer.valueState.value.text)
        assertDraftUntouched()
    }

    /** A transcript that arrives after the edit was cancelled or saved is dropped. */
    @Test
    fun endingTheEditCancelsItsDictation() {
        dictateIntoEdit()
        fixture.controller.paste()
        edits.messageId = null
        composer.finishEdit()

        assertEquals(ConversationDictationState.Idle, fixture.controller.state)
        fixture.platform.listener.onResult("late")
        assertEquals(DRAFT, composer.valueState.value)
        assertDraftUntouched()
    }

    /** Editing another message ends the first edit, so its transcript must not land in the second. */
    @Test
    fun movingToAnotherMessageKeepsTheTranscriptOutOfIt() {
        dictateIntoEdit()
        fixture.controller.paste()
        edits.messageId = "other"
        composer.beginEdit("other", "Other text")
        fixture.platform.listener.onResult("late")

        assertEquals("Other text", composer.valueState.value.text)
        assertDraftUntouched()
    }

    /** After Paste the words are wanted, so an edit that ends first leaves them for Retry into the draft. */
    @Test
    fun endingTheEditAfterPasteKeepsTheAudioForTheDraft() {
        dictateIntoEdit()
        fixture.platform.pendingCallerAudio = true
        fixture.controller.paste()
        edits.messageId = "other"
        composer.beginEdit("other", "Other text")

        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertNull(failed.target.editingMessageId)
        assertEquals(0, fixture.platform.discardedCallerAudio)
        assertDraftUntouched()
        val access = fixture.controller.composerAccess(ACCOUNT, GROUP)
        assertTrue(fixture.controller.canRetryComposerAudio(access))
        fixture.controller.retryComposerAudio(access)
        fixture.scheduler.advanceBy(500L)
        fixture.platform.pendingCallerAudio = false
        finish("spoken")

        assertEquals("Other text", composer.valueState.value.text)
        val draft = fixture.drafts.getValue(ACCOUNT to GROUP).text
        assertTrue(draft, draft.startsWith(DRAFT.text) && draft.contains("spoken"))
        assertEquals(0, sends)
    }

    /** Closing the edit by hand while still speaking drops the recording, as Cancel does. */
    @Test
    fun endingTheEditByHandWhileRecordingDropsTheRecording() {
        dictateIntoEdit()
        fixture.platform.pendingCallerAudio = true
        edits.messageId = null
        composer.finishEdit()

        assertEquals(ConversationDictationState.Idle, fixture.controller.state)
        assertDraftUntouched()
    }

    /** Nobody cancelled the edit when its conversation goes away, so a running recording is kept. */
    @Test
    fun closingTheConversationKeepsTheRecordingOfItsEdit() {
        val group = conversationTimelineTestGroup()
        val conversation = ConversationController(appState = conversationAppState(ACCOUNT), initialGroup = group)
        val composer = ComposerTextState(DRAFT, unsavedEdits = conversation.unsavedEdits)
        fixture = fixture(DRAFT, mountedEdits = { conversation.unsavedEdits })
        fixture.drafts[ACCOUNT to group.groupIdHex] = DRAFT
        conversation.appState.dictation.useController(fixture.controller)
        conversation.beginMessageEdit(MESSAGE)
        composer.beginEdit(MESSAGE, "Hello world")
        val value = composer.valueState.value
        val started = fixture.controller.requestStart(ACCOUNT, group.groupIdHex, value, editingMessageId = MESSAGE)
        assertTrue(started)
        fixture.platform.listener.onReady()
        fixture.platform.pendingCallerAudio = true

        conversation.onCleared()

        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertNull(failed.target.editingMessageId)
        assertEquals(0, fixture.platform.discardedCallerAudio)
        assertTrue(fixture.platform.pendingCallerAudio)
    }

    /** Recordings of the edit that already wait keep their speech, but never send it. */
    @Test
    fun endingTheEditPointsItsWaitingRecordingsAtTheDraft() {
        start(PasteIntoDraft)
        fixture.platform.allowAudioParking = true
        openEdit()
        val value = composer.valueState.value
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, value, editingMessageId = MESSAGE))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.paste()
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(fixture.controller.settleCurrentFailure())
        val parked = fixture.controller.parkedRecoveries.single()
        assertEquals(MESSAGE, parked.failure.target.editingMessageId)
        val queued = checkNotNull(parked.failure.target)
        fixture.controller.followUp.queue =
            listOf(
                ConversationDictationFollowUpOwner.Pending(
                    sessionId = 90L,
                    target = queued,
                    phase = ConversationDictationFollowUpOwner.Phase.Sealed,
                    mode = SendOnFinish,
                ),
            )

        edits.messageId = null
        composer.finishEdit()

        val (kept) = fixture.controller.parkedRecoveries
        val keptTarget = kept.failure.target
        assertNull(keptTarget.editingMessageId)
        assertEquals(DRAFT.text, keptTarget.capturedDraft.text)
        val (waiting) = fixture.controller.followUp.queue
        assertNull(waiting.target.editingMessageId)
        assertEquals(PasteIntoDraft, waiting.mode)
    }

    /** A dictation started in the draft keeps the draft as its target while an edit is open. */
    @Test
    fun openingAnEditLeavesADraftDictationRunning() {
        start(PasteIntoDraft)
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, DRAFT))
        openEdit()
        assertTrue(fixture.controller.sendOffered)
        fixture.controller.paste()
        finish("spoken")

        assertEquals("Hello world", composer.valueState.value.text)
        assertTrue(
            fixture.drafts
                .getValue(ACCOUNT to GROUP)
                .text
                .contains("spoken"),
        )
    }

    /** Without a composer to write to, the transcript waits and can be pasted once the edit is back. */
    @Test
    fun anUnmountedEditKeepsTheTranscriptForRecovery() {
        dictateIntoEdit()
        fixture.controller.paste()
        mounted = false
        finish("brave")

        assertDraftUntouched()
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals(MESSAGE, failed.target.editingMessageId)
        mounted = true
        fixture.controller.paste()
        assertEquals("Hello brave world", composer.valueState.value.text)
    }

    /** The conversation's own Cancel edit ends the dictation, so the wiring between the two stays covered. */
    @Test
    fun cancellingTheEditInTheConversationEndsItsDictation() {
        val group = conversationTimelineTestGroup()
        val conversation = ConversationController(appState = conversationAppState(ACCOUNT), initialGroup = group)
        val composer = ComposerTextState(DRAFT, unsavedEdits = conversation.unsavedEdits)
        fixture = fixture(DRAFT, mountedEdits = { conversation.unsavedEdits })
        conversation.appState.dictation.useController(fixture.controller)
        conversation.beginMessageEdit(MESSAGE)
        composer.beginEdit(MESSAGE, "Hello world")
        val value = composer.valueState.value
        val started = fixture.controller.requestStart(ACCOUNT, group.groupIdHex, value, editingMessageId = MESSAGE)
        assertTrue(started)
        fixture.platform.listener.onReady()

        conversation.cancelMessageEdit()

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        finish("late words")
        assertEquals("Hello world", composer.valueState.value.text)
        assertDraftUntouched()
        conversation.onCleared()
    }

    /** A stale edit target must not fall back to the draft. */
    @Test
    fun dictationNeedsTheEditToBeOpen() {
        start(PasteIntoDraft)
        val started = fixture.controller.requestStart(ACCOUNT, GROUP, DRAFT, editingMessageId = MESSAGE)

        assertFalse(started)
        assertNull(fixture.controller.state.target)
    }

    /** Creates the controller with an unsent draft and the given finish-after-silence delivery. */
    private fun start(silence: ConversationDictationDeliveryMode) {
        fixture =
            fixture(
                DRAFT,
                platform = FakePlatform().apply { pendingCallerAudio = silence == SendOnFinish },
                finishAfterSilenceMillis = { 3_000L.takeIf { silence == SendOnFinish } },
                silenceDeliveryMode = { silence },
                sendTranscriptIfOriginUnchanged = {
                    sends += 1
                    true
                },
                mountedEdits = { edits.takeIf { mounted } },
            )
    }

    /** Opens the edit with the cursor between its two words. */
    private fun openEdit() {
        edits.messageId = MESSAGE
        composer.beginEdit(MESSAGE, "Hello world")
        composer.updateValueFromUser(TextFieldValue("Hello world", TextRange(6)))
    }

    /** Opens the edit and starts listening for it. */
    private fun dictateIntoEdit(silence: ConversationDictationDeliveryMode = PasteIntoDraft) {
        start(silence)
        openEdit()
        val value = composer.valueState.value
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, value, editingMessageId = MESSAGE))
        fixture.platform.listener.onReady()
    }

    /** Delivers the recognizer's final [transcript]. */
    private fun finish(transcript: String) {
        fixture.platform.listener.onResult(transcript)
    }

    /** The unsent draft keeps its text and nothing was sent. */
    private fun assertDraftUntouched() {
        assertEquals(DRAFT, fixture.drafts.getValue(ACCOUNT to GROUP))
        assertEquals(0, fixture.writes)
        assertEquals(0, sends)
    }

    /** Stands in for the dictation controller the app would build on first use. */
    private fun AppConversationDictation.useController(controller: ConversationDictationController) {
        val field = AppConversationDictation::class.java.getDeclaredField("initialized\$delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(this) as MutableState<ConversationDictationController?>).value = controller
    }

    private companion object {
        const val MESSAGE = "message"
        val DRAFT = TextFieldValue("Unsent draft", TextRange(12))
    }
}
