package dev.ipf.whitenoise.android.ui.conversation.messages

import android.speech.tts.TextToSpeech
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsSpeechEngine
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.MsgMediaTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageBubbleEditedMarkdownBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test
    @Suppress("LongMethod")
    fun editedMarkdownTransitionsPlaybackSelectionAndStopInOneComposition() {
        val editedDocument = editedMarkdownDocument("value")
        val editedText = "Edited *value*"
        val record = editedRecord()
        val appState = appState()
        val engine = FakeMessageBubbleTtsSpeechEngine()
        appState.ttsController.attachEngine(engine)
        val controller = ConversationController(appState = appState, initialGroup = group())
        controller.editsByTarget = mapOf(MESSAGE_ID to editState(editedText))
        val item = TimelineMessage(id = "msg:$MESSAGE_ID", record = record, status = MessageStatus.Received)
        var textSelectionMode by mutableStateOf(false)
        composeRule.setThemed {
            MsgMediaTimelineRow(
                messageIdHex = MESSAGE_ID,
                item = item,
                controller = controller,
                appState = appState,
                textSelectionMode = textSelectionMode,
                onTextSelectionModeChange = { textSelectionMode = it },
                parseMarkdown = { editedDocument },
            ).Content()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited value").assertExists()
        assertNull(highlightRange("value"))
        val entry =
            runBlocking {
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = editedText,
                    senderDisplayName = "Alice",
                    parseMarkdown = { editedDocument },
                )!!
            }
        check(appState.ttsController.speak(listOf(entry), Locale.US))
        engine.range(index = 0, start = 14, end = 19)
        composeRule.waitForIdle()
        assertEquals(7 until 12, highlightRange("value"))
        composeRule
            .onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf(app.getString(R.string.tts_bar_progress, 1, 1, 1, 1)),
                ),
            )
        textSelectionMode = true
        composeRule.waitForIdle()
        assertNull(highlightRange("value"))
        composeRule.onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("Edited value").assertExists()
        textSelectionMode = false
        appState.ttsController.stop()
        composeRule.waitForIdle()
        assertNull(highlightRange("value"))
        composeRule.onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("Edited value").assertExists()
    }

    @Test
    @Suppress("LongMethod")
    fun supersededEditParseCompletingLateDoesNotRevertDisplay() {
        val parseBStarted = CompletableDeferred<Unit>()
        val parseBGate = CompletableDeferred<Unit>()
        val appState = appState()
        val engine = FakeMessageBubbleTtsSpeechEngine()
        appState.ttsController.attachEngine(engine)
        val controller = ConversationController(appState = appState, initialGroup = group())
        controller.editsByTarget = mapOf(MESSAGE_ID to editState(EDIT_A))
        val record = editedRecord()
        val item = TimelineMessage(id = "msg:$MESSAGE_ID", record = record, status = MessageStatus.Received)
        composeRule.setThemed {
            MsgMediaTimelineRow(
                messageIdHex = MESSAGE_ID,
                item = item,
                controller = controller,
                appState = appState,
                parseMarkdown = { text ->
                    when (text) {
                        EDIT_A -> editedMarkdownDocument("alpha")
                        EDIT_B -> {
                            parseBStarted.complete(Unit)
                            try {
                                parseBGate.await()
                            } catch (_: CancellationException) {
                                // Model an FFI parser that finishes after its caller was cancelled.
                                withContext(NonCancellable) { parseBGate.await() }
                            }
                            editedMarkdownDocument("beta")
                        }
                        EDIT_C -> editedMarkdownDocument("gamma")
                        else -> emptyDocument()
                    }
                },
            ).Content()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited alpha").assertExists()
        val entry =
            runBlocking {
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = EDIT_A,
                    senderDisplayName = "Alice",
                    parseMarkdown = { editedMarkdownDocument("alpha") },
                )!!
            }
        check(appState.ttsController.speak(listOf(entry), Locale.US))
        engine.range(index = 0, start = 14, end = 19)
        composeRule.waitForIdle()
        assertEquals(7 until 12, highlightRange("alpha"))
        composeRule.onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true).assertExists()
        composeRule.runOnIdle {
            controller.editsByTarget = mapOf(MESSAGE_ID to editState(EDIT_B))
        }
        composeRule.onNodeWithText(EDIT_B).assertExists()
        composeRule.onNodeWithText("Edited alpha", substring = true).assertDoesNotExist()
        assertNull(highlightRange(EDIT_B))
        composeRule.onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true).assertDoesNotExist()
        composeRule.waitUntil(timeoutMillis = 5_000) { parseBStarted.isCompleted }
        composeRule.runOnIdle {
            controller.editsByTarget = mapOf(MESSAGE_ID to editState(EDIT_C))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited gamma").assertExists()
        composeRule.onNodeWithText("Edited alpha", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Edited beta", substring = true).assertDoesNotExist()
        assertNull(highlightRange("gamma"))
        composeRule.onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true).assertDoesNotExist()
        parseBGate.complete(Unit)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited gamma").assertExists()
        composeRule.onNodeWithText("Edited alpha", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Edited beta", substring = true).assertDoesNotExist()
        assertNull(highlightRange("gamma"))
        composeRule.onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun highlightRange(text: String): IntRange? =
        composeRule
            .onNodeWithText(text, substring = true)
            .fetchSemanticsNode()
            .config
            .getOrNull(TtsReadAloudHighlightRangeKey)

    private fun editState(text: String) = editedMarkdownState(MESSAGE_ID, text)

    private fun emptyDocument() = emptyMarkdownDocument()

    private fun editedRecord() = editedMarkdownRecord(MESSAGE_ID, GROUP_ID, SENDER_ID)

    private fun appState() = conversationAppState(ACCOUNT_REF, ACCOUNT_ID)

    private fun group() = msgMediaGroup(GROUP_ID, "Edited markdown behavior group", listOf(ACCOUNT_ID))

    private class FakeMessageBubbleTtsSpeechEngine : TtsSpeechEngine {
        private val spoken = mutableListOf<Spoken>()
        private var rangeCallback: ((String?, Int, Int, Int) -> Unit)? = null

        override fun setLanguage(locale: Locale): Int = TextToSpeech.LANG_AVAILABLE

        override fun setSpeechRate(rate: Float) = Unit

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) {
            rangeCallback = onRangeStart
        }

        override fun clearCallbacks() {
            rangeCallback = null
        }

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            spoken += Spoken(text, utteranceId)
            return TextToSpeech.SUCCESS
        }

        override fun stop() = Unit

        fun range(
            index: Int,
            start: Int,
            end: Int,
        ) {
            rangeCallback?.invoke(spoken[index].utteranceId, start, end, 0)
        }

        private data class Spoken(
            val text: String,
            val utteranceId: String,
        )
    }

    private companion object {
        const val ACCOUNT_REF = "personal"
        const val EDIT_A = "Edited *alpha*"
        const val EDIT_B = "Edited *beta*"
        const val EDIT_C = "Edited *gamma*"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val SENDER_ID = "02" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
        val MESSAGE_ID = "05" + "00".repeat(31)
    }
}
