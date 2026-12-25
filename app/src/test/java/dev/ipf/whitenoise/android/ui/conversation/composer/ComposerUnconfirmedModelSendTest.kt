package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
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
    private val model = UnconfirmedAgentModel()
    private val editor = ComposerTextState(TextFieldValue("hello"))
    private val sent = mutableListOf<String>()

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

    /** Shows the composer with [editor]'s draft, the unconfirmed model's check and a settled recipient preview. */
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
                    agentModelGate = { outgoing -> model.check(outgoing) },
                    agentRecipientPreview = { outgoing -> model.preview(outgoing) },
                )
            }
        }
    }
}

/**
 * An agent's model choice that the agent left unconfirmed, tracked by a real [AgentRequestProgress], and the session
 * the agent reports. The composer's check uses the production predicate, [AgentModelChange.allowsPrompt].
 */
internal class UnconfirmedAgentModel {
    private val progress = AgentRequestProgress()
    private val choice: AgentModelChange

    init {
        val requested = AgentModelChange(AgentRequestTarget(ROW, AGENT, isSession = true), SESSION_ID, "requested", "t")
        progress.beginModelChange(requested)
        progress.observeModelSession(requested, null, now = 0L)
        choice = requireNotNull(progress.modelChange(AGENT))
        check(choice.status == AgentModelChangeStatus.Unconfirmed)
    }

    /** The composer's model check for [outgoing], blocked until the draft's choice allows a prompt. */
    fun check(outgoing: String): ComposerModelSendCheck =
        ComposerModelSendCheck(
            outgoing = outgoing,
            allowed = progress.modelChange(AGENT)?.allowsPrompt(REPORTED, allowFollowUp = false) != false,
        )

    /** Accepts the model the agent reports, as the notice's "Use" button does. */
    fun useCurrent() = progress.useCurrentModel(choice, REPORTED)

    /** The recipient preview production settles on [outgoing] before Send. */
    fun preview(outgoing: String) = ComposerAgentRecipientPreview(outgoing, listOf(AGENT)) { true }

    private companion object {
        const val AGENT = "agent"
        const val ROW = "row"
        const val SESSION_ID = "session"
        val REPORTED = AgentModelSession(ROW, SESSION_ID, "current", false, null, 1L)
    }
}
