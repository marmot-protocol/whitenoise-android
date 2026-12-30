package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A message can be deleted while its edit stays open. Speech for that edit must then reach the chat's draft. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationDeletedEditTest : ConversationDictationControllerHarness() {
    private var deleted = false
    private var mounted = true
    private lateinit var fixture: Fixture
    private val edits: ConversationUnsavedEdits =
        ConversationUnsavedEdits(isMessageDeleted = { deleted && it == MESSAGE }) {
            fixture.controller.endMessageEditDictation(ACCOUNT, GROUP, it)
        }
    private val composer = ComposerTextState(DRAFT, unsavedEdits = edits)

    /** The whole transcript goes to the draft at once, and the text field of the deleted message stays as it was. */
    @Test
    fun pasteThatStillDrainsKeepsItsWordsForTheDraft() {
        dictateIntoEdit()
        fixture.platform.pendingCallerAudio = true
        fixture.controller.paste()
        fixture.platform.listener.onResult("first words")
        fixture.scheduler.advanceBy(500L)
        deleted = true
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("last words")

        assertDraftGained("first words", "last words")
    }

    /** Audio that could not be recognized before the deletion is not released with the edit either. */
    @Test
    fun retryAfterTheDeletionRecognizesTheAudioForTheDraft() {
        dictateIntoEdit()
        fixture.platform.pendingCallerAudio = true
        fixture.controller.paste()
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        deleted = true

        fixture.controller.retry()
        fixture.scheduler.advanceBy(500L)
        assertEquals(0, fixture.platform.discardedCallerAudio)
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("spoken")

        assertDraftGained("spoken")
    }

    /** Words that wait because the editor was away take the same way once its message is gone. */
    @Test
    fun retryOfWaitingWordsAfterTheDeletionWritesTheDraft() {
        dictateIntoEdit()
        fixture.controller.paste()
        mounted = false
        fixture.platform.listener.onResult("spoken")
        assertEquals(MESSAGE, (fixture.controller.state as ConversationDictationState.Failed).target.editingMessageId)
        mounted = true
        deleted = true

        fixture.controller.retry()

        assertDraftGained("spoken")
    }

    /** Recovery had already put the first words into the edit. They are lost there, so they too reach the draft. */
    @Test
    fun wordsAlreadyWrittenIntoTheDeletedEditReachTheDraft() {
        dictateIntoEdit()
        fixture.platform.pendingCallerAudio = true
        fixture.controller.paste()
        fixture.platform.listener.onResult("first words")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(
            composer.valueState.value.text
                .contains("first words"),
        )
        fixture.controller.retry()
        fixture.scheduler.advanceBy(500L)
        deleted = true
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)

        fixture.controller.retry()

        val draft = fixture.drafts.getValue(ACCOUNT to GROUP).text
        assertTrue(draft, draft.startsWith(DRAFT.text) && draft.contains("first words"))
    }

    /** The chat knows a deletion from its own tombstone, from a deleted row and from a removed row. */
    @Test
    fun theChatKnowsEveryDeletionOfTheMessageBeingEdited() {
        val edited = timelineRecord(messageId = MESSAGE, timelineAt = 1uL)
        val trigger = TimelineUpdateTriggerFfi.MESSAGE_DELETED
        val deletions =
            mapOf<String, ConversationController.() -> Unit>(
                "own deletion" to { deletedMessageIds = deletedMessageIds + MESSAGE },
                "deleted row" to { apply(TimelineMessageChangeFfi.Upsert(trigger, edited.copy(deleted = true))) },
                "removed row" to { apply(TimelineMessageChangeFfi.Remove(MESSAGE, TimelineRemoveReasonFfi.PRUNED)) },
            )
        for ((name, delete) in deletions) {
            val conversation = openConversation(edited)
            assertFalse(name, conversation.unsavedEdits.isMessageDeleted(MESSAGE))
            conversation.delete()
            // The screen acknowledges removals, and the edit can still be open long after that.
            conversation.acknowledgeTimelineRemovals(conversation.pendingTimelineRemovedMessageIds)
            assertTrue(name, conversation.unsavedEdits.isMessageDeleted(MESSAGE))
            conversation.onCleared()
        }
    }

    /** A chat that shows [edited] and has its edit open. */
    private fun openConversation(edited: TimelineMessageRecordFfi): ConversationController {
        val appState = conversationAppState(ACCOUNT)
        val conversation = ConversationController(appState = appState, initialGroup = conversationTimelineTestGroup())
        conversation.apply(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, edited))
        conversation.beginMessageEdit(MESSAGE)
        return conversation
    }

    /** Applies one change as the live subscription does. */
    private fun ConversationController.apply(new: TimelineMessageChangeFfi) = testApplyLiveTimelineChanges(listOf(new))

    /** Opens the edit and starts listening for it. */
    private fun dictateIntoEdit() {
        fixture = fixture(DRAFT, mountedEdits = { edits.takeIf { mounted } })
        edits.messageId = MESSAGE
        composer.beginEdit(MESSAGE, "Hello world")
        val value = composer.valueState.value
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, value, editingMessageId = MESSAGE))
        fixture.platform.listener.onReady()
    }

    /** The draft kept its text and gained all [words], and the text field of the deleted message gained none. */
    private fun assertDraftGained(vararg words: String) {
        val draft = fixture.drafts.getValue(ACCOUNT to GROUP).text
        assertTrue(draft, draft.startsWith(DRAFT.text) && words.all { it in draft })
        assertEquals("Hello world", composer.valueState.value.text)
        assertEquals(ConversationDictationState.Idle, fixture.controller.state)
    }

    private companion object {
        const val MESSAGE = "message"
        val DRAFT = TextFieldValue("Unsent draft", TextRange(12))
    }
}
