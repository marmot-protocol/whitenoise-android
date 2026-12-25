package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentModelHeldSend
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAnswerRecipient
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentDraftInsert
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentDraftInsert
import dev.ipf.whitenoise.android.ui.conversation.media.MediaPreviewSendBar
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Preparation and durable send acceptance control the real composer pointer and IME affordances. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ComposerAttachmentPreparationCoverageTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val held = AgentModelHeldSend()
    private val composer = Any()

    /** Neither a tap nor IME Send may capture a caption before the agent answer finishes addressing it. */
    @Test
    fun pendingAgentAnswerBlocksCaptionSendUntilTheMentionIsReady() {
        val caption = "Example `@npub1agent`"
        val editor = ComposerTextState(TextFieldValue(caption))
        val lookup = CompletableDeferred<Boolean>()
        val recipient = AgentAnswerRecipient("npub1agent") { lookup.await() }
        val sent = mutableListOf<String>()
        lateinit var insert: AgentDraftInsert
        composeRule.setContent {
            WhiteNoiseTheme {
                insert = rememberAgentDraftInsert(editor) { _, _ -> }
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("Expected an attachment") },
                    textState = editor,
                    hasPendingAttachments = true,
                    onSendAttachments = { text, accepted ->
                        sent += text.text
                        accepted(true)
                    },
                )
            }
        }
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertIsEnabled()
        composeRule.runOnIdle { insert("Yes", recipient) }
        send.assertIsNotEnabled().performTouchInput { click() }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle {
            assertEquals(emptyList<String>(), sent)
            assertEquals(caption, editor.valueState.value.text)
            lookup.complete(false)
        }
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("@npub1agent $caption\nYes"), sent)
            assertEquals("", editor.valueState.value.text)
        }
    }

    /** Processing prevents pointer and keyboard send, preserves the caption, and restores exactly one send. */
    @Test
    fun preparationBlocksPointerAndImeUntilReady() {
        var preparing by mutableStateOf(true)
        var attachmentsSent = 0
        var textSent = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> textSent++ },
                    initialDraft = TextFieldValue("Photo caption"),
                    hasPendingAttachments = true,
                    attachmentsPreparing = preparing,
                    onSendAttachments = { _, accepted ->
                        attachmentsSent++
                        accepted(true)
                    },
                )
            }
        }
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertIsNotEnabled().performTouchInput { click() }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.onNode(hasSetTextAction()).assertTextContains("Photo caption")
        composeRule.runOnIdle {
            assertEquals(0, attachmentsSent)
            assertEquals(0, textSent)
            preparing = false
        }
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, attachmentsSent) }
    }

    /** A delayed native acceptance cannot dispatch twice; a rejection restores the same caption and action. */
    @Test
    fun pendingAcceptanceDisablesSendAndRejectionRestoresDraft() {
        var sent = 0
        var complete: ((Boolean) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("attachment draft must not send plain text") },
                    initialDraft = TextFieldValue("Keep this caption"),
                    hasPendingAttachments = true,
                    onSendAttachments = { _, accepted ->
                        sent++
                        complete = accepted
                    },
                )
            }
        }
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertIsEnabled().performClick()
        send.assertIsNotEnabled().performTouchInput { click() }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.onNode(hasSetTextAction()).assertTextContains("Keep this caption")
        composeRule.runOnIdle {
            assertEquals(1, sent)
            requireNotNull(complete)(false)
        }
        send.assertIsEnabled()
        composeRule.onNode(hasSetTextAction()).assertTextContains("Keep this caption")
    }

    /** The legacy full-screen staging bar uses a truly disabled pointer target during preparation. */
    @Test
    fun legacyPreviewSendIsDisabledUntilProcessingFinishes() {
        var preparing by mutableStateOf(true)
        var sent = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                MediaPreviewSendBar(
                    initialCaption = "Photo caption",
                    sending = false,
                    sendEnabled = !preparing,
                    preparing = preparing,
                    onSend = { sent++ },
                )
            }
        }
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertIsNotEnabled().performTouchInput { click() }
        composeRule.onNode(hasSetTextAction()).assertTextContains("Photo caption")
        composeRule.runOnIdle {
            assertEquals(0, sent)
            preparing = false
        }
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, sent) }
    }

    /** Editing a text message does not inherit an unrelated staged attachment's preparation hold. */
    @Test
    fun textEditRemainsSendableDuringStagedPreparation() {
        var edits = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> edits++ },
                    editingMessageId = "edit-target",
                    editingInitialText = "Edited caption",
                    hasPendingAttachments = true,
                    attachmentsPreparing = true,
                    onSendAttachments = { _, _ -> error("editing must not send staged media") },
                )
            }
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, edits) }
    }

    /**
     * Keyboard Send while attachments are being prepared holds nothing for an unconfirmed model, so its recovery only
     * accepts the model and never strands the draft. Once they are ready, the same Send is held.
     */
    @Test
    fun preparationHoldsNoSendForTheModelRecovery() {
        var preparing by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("Expected an attachment") },
                    initialDraft = TextFieldValue("Video caption"),
                    hasPendingAttachments = true,
                    attachmentsPreparing = preparing,
                    onSendAttachments = { _, _ -> error("The unconfirmed model holds this Send") },
                    agentModelGate = { outgoing -> blockedModelCheck(outgoing) },
                    agentRecipientPreview = { outgoing -> settledPreview(outgoing) },
                )
            }
        }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle {
            assertFalse("a Send that can't go out yet is not held", held.sends(UNCONFIRMED, composer))
            preparing = false
        }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { assertTrue(held.sends(UNCONFIRMED, composer)) }
    }

    /** Keyboard Send on an empty draft holds nothing for an unconfirmed model, since that Send could never go out. */
    @Test
    fun anEmptyDraftHoldsNoSendForTheModelRecovery() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("An empty draft sends nothing") },
                    agentModelGate = { outgoing -> blockedModelCheck(outgoing) },
                    agentRecipientPreview = { outgoing -> settledPreview(outgoing) },
                )
            }
        }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { assertFalse(held.sends(UNCONFIRMED, composer)) }
    }

    /**
     * Two keyboard Sends with no frame between them dispatch the attachments once. The second must see the first in
     * flight, or its losing claim reports false and brings Send back while the first is still sending.
     */
    @Test
    fun twoSendsBeforeTheNextFrameDispatchOnce() {
        val results = mutableListOf<(Boolean) -> Unit>()
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("Expected an attachment") },
                    initialDraft = TextFieldValue("Photo caption"),
                    hasPendingAttachments = true,
                    onSendAttachments = { _, accepted ->
                        // A second dispatch loses the staged-attachment claim and answers at once.
                        if (results.isNotEmpty()) accepted(false)
                        results += accepted
                    },
                )
            }
        }
        val config = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().config
        val imeSend = checkNotNull(config[SemanticsActions.OnImeAction].action)
        composeRule.runOnIdle {
            imeSend()
            imeSend()
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(1, results.size) }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertIsNotEnabled()
    }

    /** A recipient preview that has settled on [outgoing], which production always passes with a model gate. */
    private fun settledPreview(outgoing: String) = ComposerAgentRecipientPreview(outgoing, listOf("agent")) { true }

    /** A model check for an agent whose choice is unconfirmed, so it holds the Send it refuses. */
    private fun blockedModelCheck(outgoing: String): ComposerModelSendCheck {
        val owner = { true }
        return ComposerModelSendCheck(outgoing, allowed = false, held, composer, readChoices = { DRAFT }) { owner }
    }

    private companion object {
        val UNCONFIRMED =
            AgentModelChange(
                AgentRequestTarget("row", "agent", isSession = true),
                "session",
                "model",
                "token",
                status = AgentModelChangeStatus.Unconfirmed,
            )
        val DRAFT = AgentModelPromptChoices(setOf("agent"), listOf(UNCONFIRMED))
    }
}
