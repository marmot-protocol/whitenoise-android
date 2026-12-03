package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentQuestionCard
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The question card's one-tap pick and its reply-by-message options, with the group mention hint. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AgentQuestionPickScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val sent = mutableListOf<AgentRequest>()
    private val inserted = mutableListOf<String>()

    /** A lone exclusive question: options only, no Send answer. */
    @Test
    fun quickPickLight() = show("agent_question_quick_pick_light.png") { card(quickPickBody()) }

    /** The quick pick in the dark theme. */
    @Test fun quickPickDark() = show("agent_question_quick_pick_dark.png", dark = true) { card(quickPickBody()) }

    /** The quick pick on AMOLED black, right to left, at double font scale. */
    @Test
    fun quickPickAmoledLargeRtl() =
        show("agent_question_quick_pick_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            card(quickPickBody())
        }

    /** Tapping an option sends that answer at once, with the option's label as the words. */
    @Test
    fun quickPickSendsOnTap() {
        setContent { card(quickPickBody()) }
        composeRule.onNodeWithText("Option B").performClick()
        val request = sent.single() as AgentRequest.Questions
        assertEquals(listOf(AgentQuestionAnswer("q", listOf("b"), null)), request.answers)
        assertEquals("Option B", request.words)
    }

    /** While the answer is in flight the options stop taking taps and the card says so. */
    @Test
    fun quickPickSendingLight() =
        show("agent_question_quick_pick_sending_light.png") {
            card(quickPickBody(), status = AgentRequestStatus.Sending)
        }

    /** Several questions keep selecting and Send answer. */
    @Test
    fun severalQuestionsStillNeedSend() {
        setContent { card(quickPickBody(extra = true)) }
        composeRule.onNodeWithText("Send answer").assertIsDisplayed()
        composeRule.onAllNodesWithText("Option B")[0].performClick()
        assertEquals(emptyList<AgentRequest>(), sent)
    }

    /** In a direct chat, a reply-by-message question offers each option as a draft. */
    @Test
    fun replyByMessageLight() = show("agent_question_reply_message_light.png") { card(messageBody()) }

    /** The reply-by-message options in the dark theme. */
    @Test fun replyByMessageDark() = show("agent_question_reply_message_dark.png", dark = true) { card(messageBody()) }

    /** Tapping a reply-by-message option fills the composer and sends nothing. */
    @Test
    fun replyByMessageInsertsTheLabel() {
        setContent { card(messageBody()) }
        composeRule.onNodeWithText("Option A").performClick()
        assertEquals(listOf("Option A"), inserted)
        assertEquals(emptyList<AgentRequest>(), sent)
    }

    /** In a group the note says the agent hears only a message that mentions it or replies to it. */
    @Test
    fun replyByMessageGroupLight() =
        show("agent_question_reply_message_group_light.png") {
            card(messageBody(), group = true)
        }

    /** The group note on AMOLED black, right to left, at double font scale. */
    @Test
    fun replyByMessageGroupAmoledLargeRtl() =
        show("agent_question_reply_message_group_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            card(messageBody(), group = true)
        }

    /** A secret question never offers its options for the composer. */
    @Test
    fun secretReplyByMessageInsertsNothing() {
        setContent { card(messageBody(secret = true)) }
        composeRule.onNodeWithText("Option A").performClick()
        assertEquals(emptyList<String>(), inserted)
    }

    @androidx.compose.runtime.Composable
    private fun card(
        body: AgentItemBody.Question,
        group: Boolean = false,
        status: AgentRequestStatus = AgentRequestStatus.Idle,
    ) = AgentQuestionCard(
        AgentItem(
            rowId = "q1",
            agentPubkeyHex = "c0de",
            version = 1,
            state = AgentItemState.Waiting,
            title = "",
            text = "",
            itemId = "q1",
            session = "s",
            turn = "q1",
            body = body,
        ),
        AgentItemActions(
            agentName = "Codex",
            enabled = true,
            status = status,
            onSend = { sent += it },
            groupChat = group,
            onInsertDraft = { inserted += it },
        ),
    )

    private fun question(
        id: String = "q",
        secret: Boolean = false,
    ) = AgentQuestion(
        id = id,
        header = "Branch",
        text = "Which branch should I use?",
        options =
            listOf(
                AgentQuestionOption("a", "Option A", "Keep the current work"),
                AgentQuestionOption("b", "Option B", null),
            ),
        multiple = false,
        allowText = false,
        secret = secret,
    )

    private fun quickPickBody(extra: Boolean = false) =
        AgentItemBody.Question(
            answerViaMessage = false,
            questions = if (extra) listOf(question(), question("r")) else listOf(question()),
            answers = null,
        )

    private fun messageBody(secret: Boolean = false) =
        AgentItemBody.Question(answerViaMessage = true, questions = listOf(question(secret = secret)), answers = null)

    private fun show(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        setContent(dark, amoled, rtl, content)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name")
        assertEquals(0, sent.size + inserted.size)
    }

    private fun setContent(
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(modifier = Modifier.width(360.dp).testTag(TAG)) { content() }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val TAG = "agent-question-pick"
    }
}
