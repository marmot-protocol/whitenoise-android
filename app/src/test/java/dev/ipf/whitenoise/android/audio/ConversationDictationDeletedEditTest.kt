package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineAppMessage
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
    private var locked = false
    private lateinit var fixture: Fixture
    private val edits: ConversationUnsavedEdits =
        ConversationUnsavedEdits(isMessageDeleted = { deleted && it == MESSAGE }) {
            fixture.controller.endMessageEditDictation(ACCOUNT, GROUP, it.messageId, messageDeleted = deleted)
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

    /** Text for the deleted message cannot be saved, so the words recognized so far may not wait for Retry unseen. */
    @Test
    fun everyFailureOfTheDrainPutsTheRecognizedWordsIntoTheDraftAtOnce() {
        val endings =
            mapOf<String, Fixture.() -> Unit>(
                "the service stays silent" to { scheduler.advanceBy(FIVE_MINUTES_MILLIS) },
                "the service refuses" to {
                    platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
                },
                "Android ends the recording service" to {
                    controller.onDurableServiceDestroyed(checkNotNull(controller.notificationSessionToken))
                },
            )
        for ((name, end) in endings) {
            dictateIntoEdit()
            fixture.platform.pendingCallerAudio = true
            fixture.controller.paste()
            fixture.platform.listener.onResult("first words")
            fixture.scheduler.advanceBy(500L)
            deleted = true
            fixture.end()

            assertDraftHas(name, "first words")
            val failed = fixture.controller.state as ConversationDictationState.Failed
            assertTrue(name, failed.draftRecovered)
            assertEquals(name, 0, fixture.platform.discardedCallerAudio)

            fixture.controller.retry()
            fixture.scheduler.advanceBy(500L)
            fixture.platform.pendingCallerAudio = false
            fixture.platform.listener.onResult("last words")

            assertDraftHas(name, "first words last words")
            assertEquals(name, ConversationDictationState.Idle, fixture.controller.state)
        }
    }

    /** No draft changes behind App Lock. After it the words appear by themselves, wherever the chat was meanwhile. */
    @Test
    fun wordsOfARecordingThatAppLockEndedReachTheDraftAfterTheUnlock() {
        for (chatStaysOpen in listOf(true, false)) {
            val name = "chat stays open: $chatStaysOpen"
            dictateIntoEdit()
            fixture.platform.pendingCallerAudio = true
            fixture.platform.listener.onResult("first words")
            fixture.scheduler.advanceBy(500L)
            deleted = true
            mounted = chatStaysOpen
            locked = true
            fixture.controller.onAppLocked()
            assertEquals(name, DRAFT, fixture.drafts.getValue(ACCOUNT to GROUP))

            locked = false
            mounted = true
            fixture.controller.onAppForegrounded()

            assertDraftHas(name, "first words")
            assertTrue(name, (fixture.controller.state as ConversationDictationState.Failed).draftRecovered)
            assertEquals(name, 0, fixture.platform.discardedCallerAudio)
        }
    }

    /** Without audio left to retry, the words are all there is, and the draft takes them without any further step. */
    @Test
    fun wordsWithoutAudioReachTheDraftWhenTheServiceRefuses() {
        dictateIntoEdit()
        fixture.platform.pendingCallerAudio = true
        fixture.controller.paste()
        fixture.platform.listener.onResult("first words")
        fixture.scheduler.advanceBy(500L)
        deleted = true
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)

        assertDraftGained("first words")
    }

    /** The words wait because the editor was away. A new recording settles them first, and that saves them as well. */
    @Test
    fun wordsThatWaitReachTheDraftBeforeTheNextRecording() {
        dictateIntoEdit()
        fixture.controller.paste()
        mounted = false
        fixture.platform.listener.onResult("spoken")
        mounted = true
        deleted = true

        assertTrue(fixture.controller.settleCurrentFailure())

        assertDraftGained("spoken")
    }

    /** Words of a recording that was set aside stood only in the edit. Discard must not end them before a Retry. */
    @Test
    fun wordsOfASetAsideRecordingReachTheDraftWhenTheDeletedEditCloses() {
        for (retry in listOf(false, true)) {
            dictateIntoEdit()
            fixture.platform.allowAudioParking = true
            fixture.platform.pendingCallerAudio = true
            fixture.controller.paste()
            fixture.platform.listener.onResult("first words")
            fixture.scheduler.advanceBy(500L)
            fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            assertTrue(fixture.controller.settleCurrentFailure())
            deleted = true
            edits.messageId = null
            composer.finishEdit()

            assertEquals("Unsent draft first words", draftText())
            val access = checkNotNull(fixture.controller.parkedComposerAccess(ACCOUNT, GROUP))
            if (retry) {
                fixture.controller.retryComposerAudio(access)
                fixture.scheduler.advanceBy(500L)
                fixture.platform.pendingCallerAudio = false
                fixture.platform.listener.onResult("last words")
            } else {
                fixture.controller.discardComposerAudio(access)
            }

            assertEquals(if (retry) "Unsent draft first words last words" else "Unsent draft first words", draftText())
            assertEquals(ConversationDictationState.Idle, fixture.controller.state)
            assertFalse(fixture.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        }
    }

    /** The deleted edit is still open when the person discards the audio. Its recognized words must not go with it. */
    @Test
    fun discardWhileTheDeletedEditIsOpenKeepsItsRecognizedWords() {
        val discards =
            mapOf<String, ConversationDictationController.() -> Unit>(
                "set aside" to { discardComposerAudio(checkNotNull(parkedComposerAccess(ACCOUNT, GROUP))) },
                "in the composer" to { discardComposerAudio(composerAccess(ACCOUNT, GROUP)) },
                "on the card" to { discardOfferedRecording() },
                "in the bar" to { dismissFailure() },
            )
        for ((name, discard) in discards) {
            dictateIntoEdit()
            fixture.platform.allowAudioParking = name == "set aside"
            fixture.platform.pendingCallerAudio = true
            fixture.controller.paste()
            fixture.platform.listener.onResult("first words")
            fixture.scheduler.advanceBy(500L)
            fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            if (name == "set aside") assertTrue(fixture.controller.settleCurrentFailure())
            deleted = true

            fixture.controller.discard()

            assertEquals(name, "Unsent draft first words", draftText())
            assertEquals(name, ConversationDictationState.Idle, fixture.controller.state)
            assertFalse(name, fixture.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        }
    }

    /** Removal during listening preserves the speech before the person has pressed Paste or Stop. */
    @Test
    fun deletionWhileListeningRecoversSpeechInTheOriginalChat() {
        val conversation = openConversation(timelineRecord(messageId = MESSAGE, timelineAt = 1uL))
        val group = conversation.group.groupIdHex
        try {
            startListening(conversation.unsavedEdits, group)
            conversation.appState.dictation.useController(fixture.controller)
            fixture.platform.listener.onResult("spoken")
            conversation.apply(TimelineMessageChangeFfi.Remove(MESSAGE, TimelineRemoveReasonFfi.PRUNED))
            assertEquals("Unsent draft spoken", fixture.drafts.getValue(ACCOUNT to group).text)
        } finally {
            conversation.onCleared()
        }
    }

    /** A first echo can confirm and delete a pending edit without repeating its client token. */
    @Test
    fun firstTombstoneWithoutTokenKeepsTheLiveRecording() {
        val conversation =
            ConversationController(
                appState = conversationAppState(ACCOUNT),
                initialGroup = conversationTimelineTestGroup(),
            )
        val group = conversation.group.groupIdHex
        val id = "d4".repeat(32)
        try {
            conversation.acceptedPendingTextOptimisticIds[id] = MESSAGE
            val key = "msg:$MESSAGE"
            conversation.optimisticMessages[key] =
                TimelineMessage(key, timelineAppMessage(MESSAGE), MessageStatus.Pending)
            conversation.beginMessageEdit(MESSAGE)
            startListening(conversation.unsavedEdits, group)
            conversation.appState.dictation.useController(fixture.controller)
            fixture.platform.listener.onResult("spoken")
            val deleted = timelineRecord(messageId = id, timelineAt = 1uL).copy(deleted = true, clientToken = null)
            conversation.apply(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_DELETED, deleted))
            assertEquals(null, conversation.editingMessageId)
            assertEquals("Unsent draft spoken", fixture.drafts.getValue(ACCOUNT to group).text)
        } finally {
            conversation.onCleared()
        }
    }

    /** The app lets go of the chat before it closes the edit. The words must not depend on asking the chat again. */
    @Test
    fun wordsReachTheDraftWhenTheChatWithTheDeletedEditCloses() = checkCopiedSpeech(retry = false)

    /** Retry must append only the new words, even after the recording was set aside. */
    @Test
    fun retryExtendsTheCopiedEditOnce() = checkCopiedSpeech(retry = true)

    private fun checkCopiedSpeech(retry: Boolean) {
        for (setAside in listOf(true, false)) {
            val name = "set aside: $setAside"
            deleted = false
            mounted = true
            val conversation = openConversation(timelineRecord(messageId = MESSAGE, timelineAt = 1uL))
            val group = conversation.group.groupIdHex
            startListening(conversation.unsavedEdits, group, sharedDraft = conversation)
            conversation.appState.dictation.useController(fixture.controller)
            fixture.platform.allowAudioParking = true
            fixture.platform.pendingCallerAudio = true
            fixture.controller.paste()
            fixture.platform.listener.onResult("first words")
            fixture.scheduler.advanceBy(500L)
            fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            if (setAside) assertTrue(fixture.controller.settleCurrentFailure())
            conversation.apply(TimelineMessageChangeFfi.Remove(MESSAGE, TimelineRemoveReasonFfi.PRUNED))

            val prefix = "Hello world first words"
            assertEquals(name, prefix, conversation.appState.draftFor(ACCOUNT, group))
            if (retry) {
                fixture.controller.retryComposerAudio(fixture.controller.composerAccess(ACCOUNT, group))
                fixture.scheduler.advanceBy(500L)
                fixture.platform.pendingCallerAudio = false
                fixture.platform.listener.onResult("last words")
                assertEquals(name, ConversationDictationState.Idle, fixture.controller.state)
            }
            mounted = false
            conversation.onCleared()

            val draft = conversation.appState.draftFor(ACCOUNT, group)
            assertEquals(name, if (retry) "$prefix last words" else prefix, draft)
            if (!retry) assertEquals(name, 0, fixture.platform.discardedCallerAudio)
        }
    }

    private fun draftText() = fixture.drafts.getValue(ACCOUNT to GROUP).text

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
        deleted = false
        edits.messageId = MESSAGE
        startListening(edits, GROUP, composer)
    }

    /** Starts listening for the edit that [open] holds in the chat [group]. */
    private fun startListening(
        open: ConversationUnsavedEdits,
        group: String,
        composer: ComposerTextState = ComposerTextState(DRAFT, unsavedEdits = open),
        sharedDraft: ConversationController? = null,
    ) {
        fixture =
            fixture(
                DRAFT,
                mountedEdits = { open.takeIf { mounted } },
                appLocked = { locked },
                onDraftRead = {
                    val value = sharedDraft?.appState?.draftSnapshotFor(ACCOUNT, group)?.textFieldValue
                    if (value != null) fixture.drafts[ACCOUNT to group] = value
                },
                onDraftWritten = { sharedDraft?.appState?.setDraft(ACCOUNT, group, it) },
            )
        fixture.drafts[ACCOUNT to group] = DRAFT
        composer.beginEdit(MESSAGE, "Hello world")
        val value = composer.valueState.value
        assertTrue(fixture.controller.requestStart(ACCOUNT, group, value, editingMessageId = MESSAGE))
        fixture.platform.listener.onReady()
    }

    /** The draft kept its text and has [words] once, and the text field of the deleted message gained none. */
    private fun assertDraftHas(
        message: String,
        words: String,
    ) {
        val draft = fixture.drafts.getValue(ACCOUNT to GROUP).text
        assertTrue("$message: $draft", draft.startsWith(DRAFT.text) && draft.split(words).size == 2)
        assertEquals(message, "Hello world", composer.valueState.value.text)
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
        const val FIVE_MINUTES_MILLIS = 300_000L
        val DRAFT = TextFieldValue("Unsent draft", TextRange(12))
    }
}
