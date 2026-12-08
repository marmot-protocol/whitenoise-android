package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.EditedMarkdownBodyHarness
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class MessageBubbleEditedMarkdownTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setDeterministicTimeZone() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun resetDefaultTimeZone() {
        TimeZone.setDefault(ORIGINAL_TIME_ZONE)
    }

    @Test
    fun editedMarkdownSourceTextRequiresKindNineEdit() {
        val editState = editState("Edited *value*")
        assertEquals(
            "Edited *value*",
            messageBubbleEditedMarkdownSourceText(
                editState = editState,
                record = editedRecord(),
                deleted = false,
                persistedFailure = false,
            ),
        )
        assertNull(
            messageBubbleEditedMarkdownSourceText(
                editState = editState,
                record = editedRecord().copy(kind = 1uL),
                deleted = false,
                persistedFailure = false,
            ),
        )
        assertNull(
            messageBubbleEditedMarkdownSourceText(
                editState = editState,
                record = editedRecord(),
                deleted = true,
                persistedFailure = false,
            ),
        )
        assertNull(
            messageBubbleEditedMarkdownSourceText(
                editState = editState("   "),
                record = editedRecord(),
                deleted = false,
                persistedFailure = false,
            ),
        )
    }

    @Test
    fun editedDisplayMarkdownDocumentStaysAvailableWithoutTts() {
        val document = editedMarkdownDocument("value")
        val editState = editState("Edited *value*")
        assertEquals(
            document,
            messageBubbleEditedDisplayMarkdownDocument(
                parsedDocument = document,
                editState = editState,
                record = editedRecord(),
            ),
        )
        assertNull(
            messageBubbleEditedDisplayMarkdownDocument(
                parsedDocument = document,
                editState = null,
                record = editedRecord(),
            ),
        )
    }

    @Test
    fun normalEditedMarkdownRendersWithoutActiveTts() {
        renderEditedMarkdownHarness(textSelectionMode = false, effectivePassage = null)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited value").assertExists()
        capture("message_bubble_edited_markdown_normal_light")
    }

    @Test
    fun editedMarkdownStaysRenderedDuringTextSelection() {
        renderEditedMarkdownHarness(textSelectionMode = true, effectivePassage = null)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited value").assertExists()
        capture("message_bubble_edited_markdown_text_selection_light")
    }

    @Test
    fun activeEditedMarkdownKeepsMarkdownWhileHighlighting() {
        val editedDocument = editedMarkdownDocument("value")
        val projection =
            messageSpeakableProjection(
                bodyText = "Edited *value*",
                document = editedDocument,
                mentionDisplayName = null,
            )!!
        val passage =
            TtsPassage(
                messageIdHex = MESSAGE_ID,
                sentenceIndex = 0,
                projectionId = projection.projectionId,
                visibleWord = listOf(TtsVisibleTextSpan("b0/n1/n0", 0, 5)),
            )
        val resolver =
            buildTtsLeafHighlightResolver(passage, MESSAGE_ID, projection, preparedHighlightSpeech(projection))
        assertNotNull("resolver must be built for the active passage", resolver)
        assertNotNull("the rendered leaf must resolve to a highlight range", resolver!!("b0/n1/n0", "value"))
        renderEditedMarkdownHarness(textSelectionMode = false, effectivePassage = passage)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edited value").assertExists()
        capture("message_bubble_edited_markdown_active_playback_light")
    }

    private fun capture(name: String) {
        composeRule.onNodeWithTag(EDITED_MARKDOWN_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun renderEditedMarkdownHarness(
        textSelectionMode: Boolean,
        effectivePassage: TtsPassage?,
    ) {
        val editedDocument = editedMarkdownDocument("value")
        val editedText = "Edited *value*"
        val record = editedRecord()
        val projection =
            messageSpeakableProjection(bodyText = editedText, document = editedDocument, mentionDisplayName = null)
        assertNotNull(projection)
        val appState = appState()
        val controller = ConversationController(appState = appState, initialGroup = group())
        val item = TimelineMessage(id = "msg:$MESSAGE_ID", record = record, status = MessageStatus.Received)

        composeRule.setThemed {
            EditedMarkdownBodyHarness(
                item = item,
                controller = controller,
                appState = appState,
                bodyText = editedText,
                bodyMarkdownDocument = editedDocument,
                textSelectionMode = textSelectionMode,
                effectivePassage = effectivePassage?.copy(projectionId = projection!!.projectionId),
                projection = projection!!,
                modifier = Modifier.testTag(EDITED_MARKDOWN_TAG),
            )
        }
    }

    private fun editState(text: String) = editedMarkdownState(MESSAGE_ID, text)

    private fun editedRecord() = editedMarkdownRecord(MESSAGE_ID, "group", "alice")

    private fun appState() = conversationAppState(ACCOUNT_REF, ACCOUNT_ID)

    private fun group() = msgMediaGroup(GROUP_ID, "Edited markdown group", listOf(ACCOUNT_ID))

    private companion object {
        val ORIGINAL_TIME_ZONE: TimeZone = TimeZone.getDefault()
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
        val MESSAGE_ID = "05" + "00".repeat(31)
    }
}

private const val EDITED_MARKDOWN_TAG = "edited-markdown-display"
