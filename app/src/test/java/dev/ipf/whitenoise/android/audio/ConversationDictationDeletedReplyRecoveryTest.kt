package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.REPLY_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.lostReplyTarget
import dev.ipf.whitenoise.android.state.resolveConversationDictationReplyTarget
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A missing reply can keep the chat draft and any remaining audio without sending it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationDeletedReplyRecoveryTest : ConversationDictationRecordedAudioHarness() {
    /** Deleting the reply while the last piece is still playing leaves the next chunk for Retry. */
    @Test
    fun deletingTheReplyDuringTheLastPieceLeavesLaterAudioForRetry() {
        val chat = mountedTarget(editing = false)
        val f =
            recording(
                dictationSpeech(60),
                replyTo = REPLY_MESSAGE_ID,
                replyDeleted = chat::lostReplyTarget,
            ) {
                val reply = resolveConversationDictationReplyTarget(listOf(chat), ACCOUNT, GROUP, REPLY_MESSAGE_ID)
                reply.available == true
            }
        val laterAudio = dictationSpeech(15)
        capture(f, laterAudio)
        finish(f)
        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), dictationWords(35, 35))
        f.scheduler.advanceBy(RESTART_MILLIS)
        val asked = f.platform.sessions.size

        removeMountedMessage(chat)
        f.platform.listener.onResult(dictationWords(35, 70))
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(dictationWords(105), assertKeptForRetry(f).retainedTranscript)
        assertEquals(asked, f.platform.sessions.size)
        assertEquals(laterAudio.size, f.platform.audioBuffer!!.bufferedBytes)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(25, 105))
        assertDelivered(f, dictationWords(130))
        chat.onCleared()
    }

    /** The transport refuses the lost reply, and the transcript is written and announced once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendToADeletedReplySavesTheTranscriptOnceAndShowsTheNotice() =
        runTest {
            for (draft in listOf("", "Draft")) {
                val chat = mountedTarget(editing = false)
                var refusedSends = 0
                var notices = 0
                val f =
                    fixture(
                        draft = TextFieldValue(draft, TextRange(draft.length)),
                        targetReplyDeleted = chat::lostReplyTarget,
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            refusedSends++
                            false
                        },
                        onSendBlocked = { notices++ },
                    )
                assertTrue(f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), REPLY_MESSAGE_ID))
                f.platform.listener.onReady()
                f.controller.send()
                removeMountedMessage(chat)
                f.platform.listener.onResult("hello")
                advanceUntilIdle()

                assertEquals(1, refusedSends)
                assertEquals(1, notices)
                val expected = listOf(draft, "hello").filter(String::isNotEmpty).joinToString(" ")
                assertEquals(expected, f.drafts.getValue(key()).text)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
                chat.onCleared()
            }
        }

    /** The saved prefix belongs to the same draft when Retry drops a reply that disappeared during recovery. */
    @Test
    fun retryAfterAReplyIsDeletedKeepsTheAlreadySavedWordsOnce() {
        val chat = mountedTarget(editing = false)
        val f = recording(dictationSpeech(60), replyTo = REPLY_MESSAGE_ID, replyDeleted = chat::lostReplyTarget)
        finish(f)
        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), null, null, null)
        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        assertEquals(dictationWords(35), f.drafts.getValue(key()).text)

        removeMountedMessage(chat)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
        chat.onCleared()
    }
}

internal fun mountedTarget(editing: Boolean): ConversationController {
    val chat =
        ConversationController(
            appState = conversationAppState(ACCOUNT),
            initialGroup = conversationTimelineTestGroup().copy(groupIdHex = GROUP),
            accountRefOverride = ACCOUNT,
        )
    val message = timelineRecord(messageId = REPLY_MESSAGE_ID, timelineAt = 1uL)
    val upsert = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, message)
    chat.testApplyLiveTimelineChanges(listOf(upsert))
    if (editing) {
        chat.beginMessageEdit(REPLY_MESSAGE_ID)
        ComposerTextState(TextFieldValue(""), unsavedEdits = chat.unsavedEdits).beginEdit(REPLY_MESSAGE_ID, "hello")
    } else {
        chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
    }
    return chat
}

internal fun removeMountedMessage(chat: ConversationController) {
    val removal = TimelineMessageChangeFfi.Remove(REPLY_MESSAGE_ID, TimelineRemoveReasonFfi.PRUNED)
    chat.testApplyLiveTimelineChanges(listOf(removal))
}
