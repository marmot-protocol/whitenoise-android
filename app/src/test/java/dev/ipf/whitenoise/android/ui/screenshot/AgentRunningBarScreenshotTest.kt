package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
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
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_NEEDS_YOU_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_WORKING_LIST_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_WORKING_SUMMARY_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_WORKING_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentNeedsYou
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentQuestionCard
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRunningBarContent
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentWorkingList
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentWorkingTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** The bar above the composer (Review row, the working agents' row and its Stops) and the secret question card. */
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

    /** Two working agents share one named row under Review; their Stops wait behind it. */
    @Test fun workingTwoLight() {
        show("agent_working_two_light.png") { bar(needsYou(2), working("Codex", "Claude")) }
        composeRule.onNodeWithText("Codex and Claude working").assertIsDisplayed()
        composeRule.onAllNodesWithTag(AGENT_WORKING_TAG).assertCountEquals(0)
        composeRule.onNodeWithTag(AGENT_WORKING_SUMMARY_TAG).assertHeightIsAtLeast(48.dp)
    }

    /** More than two working agents are counted. */
    @Test fun workingFourLight() {
        show("agent_working_four_light.png") { bar(null, working("Codex", "Claude", "Goose", "Aider")) }
        composeRule.onNodeWithText("4 agents working").assertIsDisplayed()
    }

    /** Two names too long for one line are counted instead of cut. */
    @Test fun workingLongNamesLight() {
        show("agent_working_long_names_light.png") { bar(null, working(LONG_NAME, "Claude")) }
        composeRule.onNodeWithText("2 agents working").assertIsDisplayed()
    }

    /** On a narrow screen two short names that no longer fit are counted. */
    @Test fun workingNarrowLight() {
        show("agent_working_narrow_light.png", width = 200.dp) { bar(null, working("Codex", "Claude")) }
        composeRule.onNodeWithText("2 agents working").assertIsDisplayed()
    }

    /** The row on AMOLED black, right to left, at double font scale. */
    @Test fun workingAmoledLargeRtl() =
        show("agent_working_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            bar(needsYou(1), working("Codex", "Claude"))
        }

    /** The opened list pairs each working agent's name with its Stop. */
    @Test fun workingListLight() {
        show("agent_working_list_light.png") { AgentWorkingList(working("Codex", "Claude", "Goose", "Aider")) }
    }

    /** The opened list on AMOLED black, right to left, at double font scale. */
    @Test fun workingListAmoledLargeRtl() =
        show("agent_working_list_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            AgentWorkingList(working("Codex", LONG_NAME))
        }

    @Test fun workingOneLight() = show("agent_working_one_light.png") { bar(null, working("Claude")) }

    @Test fun workingOneUnansweredAmoledLargeRtl() =
        show("agent_working_one_unanswered_amoled_large_rtl.png", dark = true, amoled = true, rtl = true) {
            val row = working(LONG_NAME).single()
            bar(null, listOf(row.copy(actions = row.actions.copy(noResponse = true))))
        }

    /** TalkBack reads the working agents' names, that the row is collapsed, and that it opens their Stops. */
    @Test fun workingRowAnnouncesNamesAndAction() {
        setContent(dark = false, amoled = false, rtl = false) { bar(null, working("Codex", "Claude", "Goose")) }
        val collapsed = context.getString(R.string.onboarding_details_collapsed)
        val description = context.getString(R.string.agent_working_description, "Codex, Claude, and Goose")
        composeRule
            .onNodeWithContentDescription(description)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, collapsed))
            .assert(
                SemanticsMatcher("opens each agent's Stop") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label ==
                        context.getString(R.string.agent_working_show_stops)
                },
            )
    }

    /** Tapping the row lists every working turn, and each Stop interrupts only its own agent's turn. */
    @Test fun eachStopInTheListStopsItsOwnAgent() {
        setContent(dark = false, amoled = false, rtl = false) { bar(null, working("Codex", "Claude", "Goose")) }
        composeRule.onNodeWithTag(AGENT_WORKING_SUMMARY_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag(AGENT_WORKING_TAG).assertCountEquals(3)
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.agent_turn_stop_description, "Claude"))
            .performClick()
        assertEquals(listOf<Any>("Claude" to AgentRequest.Interrupt(context.getString(R.string.agent_turn_stop))), sent)
    }

    /** A Stop sent from the list reads Stopping on that agent's row only, until the agent answers. */
    @Test fun stopInTheListReadsStopping() {
        val rows =
            working("Codex", "Claude").mapIndexed { index, row ->
                if (index == 1) row.copy(actions = row.actions.copy(status = AgentRequestStatus.Sending)) else row
            }
        setContent(dark = false, amoled = false, rtl = false) { AgentWorkingList(rows) }
        composeRule.onAllNodesWithText(context.getString(R.string.agent_turn_stopping)).assertCountEquals(1)
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.agent_turn_stop_description, "Codex"))
            .assertIsDisplayed()
    }

    /** When the popup closes, the remaining agent is still named and its Stop targets only that agent. */
    @Test fun theListClosesWhenOneAgentIsLeft() {
        var names by mutableStateOf(listOf("Codex", "Claude", "Goose"))
        setContent(dark = false, amoled = false, rtl = false) { bar(null, working(*names.toTypedArray())) }
        composeRule.onNodeWithTag(AGENT_WORKING_SUMMARY_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_WORKING_LIST_TAG).assertExists()

        names = listOf("Codex", "Claude")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_WORKING_LIST_TAG).assertExists()

        names = listOf("Codex")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_WORKING_SUMMARY_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_WORKING_LIST_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.agent_working_description, "Codex")).assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.agent_turn_stop_description, "Codex"))
            .assertTouchHeightIsEqualTo(48.dp)
            .performClick()
        assertEquals(listOf<Any>("Codex" to AgentRequest.Interrupt(context.getString(R.string.agent_turn_stop))), sent)

        names = listOf("Codex", "Claude")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_WORKING_SUMMARY_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(AGENT_WORKING_LIST_TAG).assertDoesNotExist()
    }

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

    /** The bar's content with [needs] and [working] rows. */
    @androidx.compose.runtime.Composable
    private fun bar(
        needs: AgentNeedsYou?,
        working: List<AgentWorkingTurn> = emptyList(),
    ) = AgentRunningBarContent(needs, working)

    /** A Review row for [count] waiting requests that counts taps on Review. */
    private fun needsYou(count: Int) =
        AgentNeedsYou(
            count = count,
            agentName = "Codex",
            subtitle = if (count == 1) "Run npm test" else null,
            onReview = { reviews++ },
        )

    /** A working turn for each of [names]; each Stop records the agent's name with the request. */
    private fun working(vararg names: String) =
        names.mapIndexed { index, name ->
            val key = "c0d$index"
            AgentWorkingTurn(
                turn = item("t-$key", AgentItemBody.Turn(durationMs = null), key),
                name = name,
                actions = AgentItemActions(agentName = name, enabled = true, onSend = { sent += name to it }),
            )
        }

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
        const val LONG_NAME = "Release notes reviewer for the Android client"
    }
}
