package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.EditedMarkdownBodyHarness
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.editedMarkdownRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageBubbleTtsProjectionWiringTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test
    fun staleProjectionIdSuppressesReadAloudProgressSemantics() {
        val progress = progress()
        val gateInput = gateInput()
        val state =
            resolveMessageBubbleTtsProjectionState(
                gateInput = gateInput,
                projectionId = "current-projection",
                progress = progress,
            )
        assertNull(state.effectivePassage)
        assertNull(state.effectiveProgress)
        composeRule.setThemed {
            readAloudMessageSemantics(progress = state.effectiveProgress) {
                Surface(Modifier.testTag("message-body")) {}
            }
        }
        composeRule.onNodeWithTag("tts-read-aloud-progress").assertDoesNotExist()
    }

    @Test
    fun matchingProjectionIdKeepsReadAloudProgressSemantics() {
        val progress = progress()
        val gateInput = gateInput()
        val state =
            resolveMessageBubbleTtsProjectionState(
                gateInput = gateInput,
                projectionId = MATCHING_PROJECTION_ID,
                progress = progress,
            )
        assertEquals(passage(), state.effectivePassage)
        assertEquals(progress, state.effectiveProgress)
        composeRule.setThemed {
            readAloudMessageSemantics(progress = state.effectiveProgress) {
                Surface(Modifier.testTag("message-body")) {}
            }
        }
        composeRule
            .onNodeWithTag("tts-read-aloud-progress")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf(app.getString(R.string.tts_bar_progress, 2, 3, 1, 2)),
                ),
            )
    }

    @Test
    fun deletedCandidateGateSuppressesReadAloudProgressSemantics() {
        val progress = progress()
        val gateInput = gateInput(deleted = true, speakableIdentity = null)
        val state =
            resolveMessageBubbleTtsProjectionState(
                gateInput = gateInput,
                projectionId = MATCHING_PROJECTION_ID,
                progress = progress,
            )
        assertFalse(state.candidate)
        assertNull(state.effectivePassage)
        assertNull(state.effectiveProgress)
        composeRule.setThemed {
            readAloudMessageSemantics(progress = state.effectiveProgress) {
                Surface(Modifier.testTag("message-body")) {}
            }
        }
        composeRule.onNodeWithTag("tts-read-aloud-progress").assertDoesNotExist()
    }

    @Test
    @Suppress("LongMethod")
    fun activeEditedMarkdownBubbleResolvesHighlightFromSharedProjection() =
        runBlocking {
            val editedDocument = editedMarkdownDocument("value")
            val record = editedRecord()
            val editedText = "Edited *value*"
            val ttsEntry =
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = editedText,
                    senderDisplayName = "Alice",
                    parseMarkdown = { editedDocument },
                )!!
            val projection =
                messageSpeakableProjection(
                    bodyText = editedText,
                    document = editedDocument,
                    mentionDisplayName = null,
                )!!
            val passage =
                TtsPassage(
                    messageIdHex = MESSAGE_ID,
                    sentenceIndex = 0,
                    projectionId = ttsEntry.projectionId,
                    visibleWord = listOf(TtsVisibleTextSpan("b0/n1/n0", 0, 5)),
                )
            val gateInput =
                MessageBubbleTtsGateInput(
                    messageIdHex = MESSAGE_ID,
                    ttsHighlightPassage = passage,
                    textSelectionMode = false,
                    deleted = false,
                    persistedFailure = false,
                    speakableIdentity = MessageBubbleTtsSpeakableIdentity(bodyText = editedText),
                )
            val state =
                resolveMessageBubbleTtsProjectionState(
                    gateInput = gateInput,
                    projectionId = projection.projectionId,
                    progress = null,
                )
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
                    effectivePassage = state.effectivePassage!!,
                    projection = projection,
                )
            }

            composeRule.waitForIdle()
            composeRule.onNodeWithText("Edited value").assertExists()
            val semantics =
                composeRule
                    .onNodeWithText("Edited value")
                    .fetchSemanticsNode()
                    .config
            assertEquals(7 until 12, semantics.getOrNull(TtsReadAloudHighlightRangeKey))
        }

    private fun gateInput(
        deleted: Boolean = false,
        speakableIdentity: MessageBubbleTtsSpeakableIdentity? =
            MessageBubbleTtsSpeakableIdentity(bodyText = "Hello world"),
    ) = MessageBubbleTtsGateInput(
        messageIdHex = MESSAGE_ID,
        ttsHighlightPassage = passage(),
        textSelectionMode = false,
        deleted = deleted,
        persistedFailure = false,
        speakableIdentity = speakableIdentity,
    )

    private fun passage() =
        TtsPassage(
            messageIdHex = MESSAGE_ID,
            sentenceIndex = 0,
            projectionId = MATCHING_PROJECTION_ID,
        )

    private fun progress() =
        TtsReadAloudProgress(
            sentenceIndex = 1,
            sentenceCount = 3,
            messageIndex = 0,
            messageCount = 2,
        )

    private fun editedRecord() = editedMarkdownRecord(MESSAGE_ID, GROUP_ID, SENDER_ID)

    private fun appState() = conversationAppState(ACCOUNT_REF, ACCOUNT_ID)

    private fun group() = msgMediaGroup(GROUP_ID, "TTS projection group", listOf(ACCOUNT_ID))

    private companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val SENDER_ID = "02" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
        val MESSAGE_ID = "05" + "00".repeat(31)
        const val MATCHING_PROJECTION_ID = "shared-projection"
    }
}
