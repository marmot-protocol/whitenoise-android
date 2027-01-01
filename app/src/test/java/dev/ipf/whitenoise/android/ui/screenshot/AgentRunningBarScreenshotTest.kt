package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_NEEDS_YOU_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentNeedsYou
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentQuestionCard
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRunningBarContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** The Review row above the composer and the secret question card. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AgentRunningBarScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var reviews = 0
    private val sent = mutableListOf<Any>()

    /** One waiting request names the agent and the item, and Review jumps to it. */
    @Test fun needsYouLight() {
        show("agent_needs_you_light.png") { bar(needsYou(1)) }
        composeRule.onNodeWithTag(AGENT_NEEDS_YOU_TAG).assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.agent_needs_you_review_description, "Codex"))
            .performClick()
        assertEquals(1, reviews)
    }

    /** The Review row on AMOLED black, right to left, at double font scale. */
    @Test
    fun needsYouAmoledLargeRtl() {
        show("agent_needs_you_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) { bar(needsYou(1)) }
    }

    /** Several waiting requests show a count instead of one agent and item. */
    @Test fun needsYouManyLight() = show("agent_needs_you_many_light.png") { bar(needsYou(3)) }

    /** In a chat with only the agent, the secret question takes a masked answer. */
    @Test fun secretAllowedLight() = show("agent_question_secret_allowed_light.png") { secret(allowed = true) }

    /** Typing a secret answer and sending it keeps the text out of the words and clears the field. */
    @Test fun secretAnswerSendsPrivately() {
        setContent(dark = false, amoled = false, rtl = false) { secret(allowed = true) }
        composeRule.onNode(hasSetTextAction()).performTextInput("hunter2")
        composeRule.onNodeWithText(context.getString(R.string.agent_question_send)).assertIsEnabled().performClick()
        val request = sent.single() as AgentRequest.Questions
        assertEquals(context.getString(R.string.agent_question_answered_secret), request.words)
        assertEquals(listOf(AgentQuestionAnswer("q", emptyList(), "hunter2")), request.answers)
        assertTrue("the request is marked secret for the check under the lock", request.secret)
        composeRule
            .onNode(hasSetTextAction())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    /** When the chat stops qualifying as the answer leaves, nothing goes, the answer stays and the card says why. */
    @Test fun refusedSecretAnswerKeepsTheTypedAnswerAndSaysWhy() {
        setContent(dark = false, amoled = false, rtl = false) { secret(allowed = true, rosterAllows = false) }
        val refused = context.getString(R.string.agent_question_secret_refused)
        composeRule.onNodeWithText(refused).assertDoesNotExist()
        composeRule.onNode(hasSetTextAction()).performTextInput("hunter2")
        composeRule.onNodeWithText(context.getString(R.string.agent_question_send)).performClick()
        assertEquals(emptyList<Any>(), sent)
        composeRule.onNodeWithText(refused).assertIsDisplayed()
        composeRule
            .onNode(hasSetTextAction())
            .assert(
                SemanticsMatcher("keeps the typed answer") {
                    val text = it.config.getOrElseNullable(SemanticsProperties.EditableText) { null }
                    text?.text?.length == "hunter2".length
                },
            )
    }

    /** A send refused after the tap, under the commit lock or by MDK, keeps the typed answer for a later try. */
    @Test fun secretAnswerRefusedAfterTheTapKeepsTheTypedAnswer() {
        setContent(dark = false, amoled = false, rtl = false) { secret(allowed = true, admits = false) }
        composeRule.onNode(hasSetTextAction()).performTextInput("hunter2")
        composeRule.onNodeWithText(context.getString(R.string.agent_question_send)).performClick()
        assertEquals(1, sent.size)
        composeRule
            .onNode(hasSetTextAction())
            .assert(
                SemanticsMatcher("keeps the typed answer") {
                    val text = it.config.getOrElseNullable(SemanticsProperties.EditableText) { null }
                    text?.text?.length == "hunter2".length
                },
            )
    }

    /** In a larger chat it sends the reader to the terminal. */
    @Test fun secretBlockedLight() = show("agent_question_secret_blocked_light.png") { secret(allowed = false) }

    /** The bar's content with its [needs] row. */
    @androidx.compose.runtime.Composable
    private fun bar(needs: AgentNeedsYou?) = AgentRunningBarContent(needs)

    /** A Review row for [count] waiting requests that counts taps on Review. */
    private fun needsYou(count: Int) =
        AgentNeedsYou(
            count = count,
            agentName = "Codex",
            subtitle = if (count == 1) "Run npm test" else null,
            onReview = { reviews++ },
        )

    /**
     * A secret question card: [allowed] is the roster as drawn, [rosterAllows] the roster as the answer leaves, and
     * [admits] MDK's admission.
     */
    @androidx.compose.runtime.Composable
    private fun secret(
        allowed: Boolean,
        rosterAllows: Boolean = true,
        admits: Boolean = true,
    ) {
        val body =
            AgentItemBody.Question(
                answerViaMessage = false,
                questions =
                    listOf(
                        AgentQuestion(
                            id = "q",
                            header = "Token",
                            text = "Paste the deploy token",
                            options = emptyList(),
                            multiple = false,
                            allowText = true,
                            secret = true,
                        ),
                    ),
                answers = null,
            )
        AgentQuestionCard(
            item("q1", body, "c0de"),
            AgentItemActions(
                agentName = "Codex",
                enabled = true,
                secretAnswers = allowed,
                onSend = { sent += it },
                onSendSecret = { request, onAdmitted ->
                    rosterAllows.also {
                        if (it) {
                            sent += request
                            onAdmitted(admits)
                        }
                    }
                },
            ),
        )
    }

    /** A waiting item from [agent] with [body]. */
    private fun item(
        rowId: String,
        body: AgentItemBody,
        agent: String,
    ) = AgentItem(
        rowId = rowId,
        agentPubkeyHex = agent,
        version = 1,
        state = AgentItemState.Waiting,
        title = "",
        text = "",
        itemId = rowId,
        session = "s",
        turn = rowId,
        body = body,
    )

    /** Draws [content] in the chosen theme and direction, records it as [name], and checks nothing was sent. */
    private fun show(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        width: Dp = 360.dp,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        setContent(dark, amoled, rtl, width, content)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name")
        assertEquals(0, sent.size)
    }

    private fun setContent(
        dark: Boolean,
        amoled: Boolean,
        rtl: Boolean,
        width: Dp = 360.dp,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                Surface(modifier = Modifier.width(width).testTag(TAG)) { content() }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val TAG = "agent-running-bar"
    }
}
