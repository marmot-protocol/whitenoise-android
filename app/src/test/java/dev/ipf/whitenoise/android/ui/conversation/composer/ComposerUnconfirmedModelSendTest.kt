package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import dev.ipf.whitenoise.android.state.AgentModelSession
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * While an agent's model choice on the draft is unconfirmed, keyboard Send does what the disabled Send button does: it
 * keeps the draft and sends nothing. Accepting the agent's current model only accepts it, and the person then sends the
 * draft with a separate Send (#5497).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ComposerUnconfirmedModelSendTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var model = UnconfirmedAgentModel()
    private val editor = ComposerTextState(TextFieldValue("hello"))
    private val sent = mutableListOf<String>()
    private var recipientsKnown by mutableStateOf(true)
    private var mentionsKnown by mutableStateOf(true)

    /** Keyboard Send and the Send button both keep the draft, Use sends nothing, and the next Send sends it once. */
    @Test
    fun keyboardSendKeepsTheDraftAndUseOnlyAcceptsTheModel() {
        showComposer()
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertIsNotEnabled().performTouchInput { click() }
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle {
            assertEquals("neither Send sends while the model is unconfirmed", emptyList<String>(), sent)
            model.useCurrent()
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals("accepting the model sends nothing", emptyList<String>(), sent) }
        composeRule.onNode(hasSetTextAction()).assertTextContains("hello")

        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(listOf("hello"), sent) }
    }

    /** Keyboard Send while the recipients are read, then Use, leave the draft: the settled read sends nothing. */
    @Test
    fun useWhileTheRecipientsAreReadSendsNothingUntilANewSend() {
        recipientsKnown = false
        mentionsKnown = false
        showComposer()
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { model.useCurrent() }
        settleRecipients()
        assertOnlyANewSendPublishes()
    }

    /** A keyboard Send the model refused never waits, so a choice dismissed before the read settles sends nothing. */
    @Test
    fun aRefusedKeyboardSendDoesNotWaitForTheRecipients() {
        recipientsKnown = false
        showComposer()
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { model.dismiss() }
        settleRecipients()
        assertOnlyANewSendPublishes()
    }

    /** A Send already waiting for its recipients ends when a model is accepted with Use, so Use never publishes it. */
    @Test
    fun useEndsASendWaitingForItsRecipients() {
        model = UnconfirmedAgentModel(unconfirmed = false)
        recipientsKnown = false
        showComposer()
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { model.requestUnconfirmed() }
        composeRule.waitForIdle()
        composeRule.runOnIdle { model.useCurrent() }
        settleRecipients()
        assertOnlyANewSendPublishes()
    }

    /** A Send waiting after an earlier Use still goes out when the used-up choice takes the model check away. */
    @Test
    fun aWaitingSendSurvivesTheLastModelChoiceBeingUsedUp() {
        model.useCurrent()
        recipientsKnown = false
        showComposer()
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { model.finish() }
        settleRecipients()
        composeRule.runOnIdle { assertEquals("the waiting Send went out once", listOf("hello"), sent) }
    }

    /** Keyboard Send while a confirmed model's check and preview still read the recipients waits, then goes out. */
    @Test
    fun keyboardSendWhileAConfirmedModelReadsItsRecipientsGoesOutOnceTheyAreKnown() {
        model.useCurrent()
        recipientsKnown = false
        mentionsKnown = false
        showComposer()
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { assertEquals("nothing goes out yet", emptyList<String>(), sent) }
        settleRecipients()
        composeRule.runOnIdle { assertEquals("the waiting Send went out once", listOf("hello"), sent) }
    }

    /** A keyboard Send waits for the model check's own read of the recipients when the preview already knows them. */
    @Test
    fun keyboardSendWaitsForTheModelChecksOwnRead() {
        model.useCurrent()
        mentionsKnown = false
        showComposer()
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), sent) }
        settleRecipients()
        composeRule.runOnIdle { assertEquals("the waiting Send went out once", listOf("hello"), sent) }
    }

    /** Finishes the recipient reads the composer is waiting on, the preview's and the model check's. */
    private fun settleRecipients() {
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            recipientsKnown = true
            mentionsKnown = true
        }
        composeRule.waitForIdle()
    }

    /** Checks that nothing was sent and the draft stayed, then that one separate Send sends it once. */
    private fun assertOnlyANewSendPublishes() {
        composeRule.runOnIdle { assertEquals("nothing goes out without a new Send", emptyList<String>(), sent) }
        composeRule.onNode(hasSetTextAction()).assertTextContains("hello")
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(listOf("hello"), sent) }
    }

    /** Shows the composer with [editor]'s draft, the model's check and recipients known once [recipientsKnown]. */
    private fun showComposer() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { text, accepted ->
                        sent += text
                        accepted()
                    },
                    textState = editor,
                    agentModelGate = if (model.tracked) { outgoing -> model.check(outgoing, mentionsKnown) } else null,
                    agentRecipientPreview = { outgoing -> model.preview(outgoing, recipientsKnown) },
                )
            }
        }
    }
}

/**
 * An agent's model choice that the agent left unconfirmed, tracked by a real [AgentRequestProgress], and the session
 * the agent reports. The composer's check uses the production predicate, [AgentModelChange.allowsPrompt]. With
 * [unconfirmed] false, no choice is made until [requestUnconfirmed].
 */
internal class UnconfirmedAgentModel(
    unconfirmed: Boolean = true,
) {
    private val progress = AgentRequestProgress()
    private var choice: AgentModelChange? = null

    init {
        if (unconfirmed) requestUnconfirmed()
    }

    /** Asks the agent for another model, which it leaves unconfirmed. */
    fun requestUnconfirmed() {
        val requested = AgentModelChange(AgentRequestTarget(ROW, AGENT, isSession = true), SESSION_ID, "requested", "t")
        progress.beginModelChange(requested)
        progress.observeModelSession(requested, null, now = 0L)
        val made = requireNotNull(progress.modelChange(AGENT))
        check(made.status == AgentModelChangeStatus.Unconfirmed)
        choice = made
    }

    /**
     * The composer's model check for [outgoing], built as production builds it: blocked until the draft's choice allows
     * a prompt, and still reading the addressed agents until [mentionsKnown].
     */
    fun check(
        outgoing: String,
        mentionsKnown: Boolean = true,
    ): ComposerModelSendCheck =
        composerModelSendCheckFor(outgoing, setOf(AGENT).takeIf { mentionsKnown }, progress.modelAnswers) {
            progress.modelChange(AGENT)?.allowsPrompt(REPORTED, allowFollowUp = false) != false
        }

    /** Accepts the model the agent reports, as the notice's "Use" button does. */
    fun useCurrent() = progress.useCurrentModel(requireNotNull(choice), REPORTED)

    /** Whether a model choice is tracked. Production has no model check without one. */
    val tracked: Boolean get() = progress.trackedModelAgents.isNotEmpty()

    /** Uses up the current choice, as a published prompt that carried it does. */
    fun finish() = progress.finishModelPrompt(requireNotNull(progress.modelChange(AGENT)))

    /** Drops the unconfirmed choice, as the notice's dismiss button does. */
    fun dismiss() = progress.dismissModelChange(requireNotNull(choice))

    /** The recipient preview for [outgoing], which production settles before Send; [known] false keeps it reading. */
    fun preview(
        outgoing: String,
        known: Boolean = true,
    ) = ComposerAgentRecipientPreview(outgoing, listOf(AGENT).takeIf { known }) { known }

    private companion object {
        const val AGENT = "agent"
        const val ROW = "row"
        const val SESSION_ID = "session"
        val REPORTED = AgentModelSession(ROW, SESSION_ID, "current", false, null, 1L)
    }
}
