package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies AgentQuestionCard reconciles option selections across question revisions (secrecy changes,
 * single/multiple mode changes, and removed options) and rejects invalid single-choice cardinality.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentQuestionSelectionReconciliationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Changing a question from secret to ordinary clears prior selections so private choices never leak. */
    @Test
    fun secrecyChangeClearsPriorOptionSelectionAndPreventsSummaryLeak() {
        var currentItem by mutableStateOf(questionItem(secret = true, multiple = false, allowText = true))
        val sentOrdinary = mutableListOf<AgentRequest.Questions>()
        val actions =
            AgentItemActions(
                agentName = "Agent",
                enabled = true,
                secretAnswers = true,
                onSend = { sentOrdinary += it as AgentRequest.Questions },
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentQuestionCard(item = currentItem, actions = actions)
            }
        }
        val sendLabel = composeRule.activity.getString(R.string.agent_question_send)
        composeRule.onNodeWithText("Private Prod Key").performClick()
        composeRule.onNodeWithText(sendLabel).assertIsEnabled()

        // Same rowId and question id, revised from secret to ordinary.
        currentItem = questionItem(secret = false, multiple = false, allowText = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(sendLabel).assertIsNotEnabled()

        // Fresh selection sends only the new ordinary option, never the prior private choice.
        composeRule.onNodeWithText("Staging Key").performClick()
        composeRule.onNodeWithText(sendLabel).assertIsEnabled().performClick()
        assertEquals(1, sentOrdinary.size)
        val submitted = sentOrdinary.single()
        assertFalse(submitted.secret)
        assertEquals(listOf("o2"), submitted.answers.single().optionIds)
        assertEquals("Staging Key", submitted.words)
        assertFalse("Private Prod Key" in submitted.words)
    }

    /** Changing a question from multiple-choice to single-choice clears prior multi-selection. */
    @Test
    fun multipleToSingleModeChangeRequiresFreshSelection() {
        var currentItem by mutableStateOf(questionItem(secret = false, multiple = true, allowText = true))
        val sent = mutableListOf<AgentRequest.Questions>()
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentQuestionCard(
                    item = currentItem,
                    actions =
                        AgentItemActions(
                            agentName = "Agent",
                            enabled = true,
                            onSend = { sent += it as AgentRequest.Questions },
                        ),
                )
            }
        }
        val sendLabel = composeRule.activity.getString(R.string.agent_question_send)
        composeRule.onNodeWithText("Private Prod Key").performClick()
        composeRule.onNodeWithText("Staging Key").performClick()
        composeRule.onNodeWithText(sendLabel).assertIsEnabled()

        currentItem = questionItem(secret = false, multiple = false, allowText = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(sendLabel).assertIsNotEnabled()

        composeRule.onNodeWithText("Staging Key").performClick()
        composeRule.onNodeWithText(sendLabel).assertIsEnabled().performClick()
        val submitted = sent.single()
        assertEquals(listOf("o2"), submitted.answers.single().optionIds)
    }

    /** Removing an already-selected option prunes it from selection state. */
    @Test
    fun obsoleteOptionIdIsPrunedOnRecomposition() {
        var currentItem by mutableStateOf(questionItem(secret = false, multiple = true, allowText = false))
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentQuestionCard(
                    item = currentItem,
                    actions = AgentItemActions(agentName = "Agent", enabled = true),
                )
            }
        }
        val sendLabel = composeRule.activity.getString(R.string.agent_question_send)
        composeRule.onNodeWithText("Private Prod Key").performClick()
        composeRule.onNodeWithText(sendLabel).assertIsEnabled()

        currentItem =
            questionItem(
                secret = false,
                multiple = true,
                allowText = false,
                options = listOf(AgentQuestionOption("o2", "Staging Key", null)),
            )
        composeRule.waitForIdle()
        composeRule.onNodeWithText(sendLabel).assertIsNotEnabled()
    }

    /** Answer construction and submission reject multiple options on a single-choice question. */
    @Test
    fun answerBuilderAndSendRejectSingleChoiceCardinalityViolation() {
        val singleBody =
            questionItem(secret = false, multiple = false, allowText = false).body as AgentItemBody.Question
        val multiBody =
            questionItem(secret = false, multiple = true, allowText = false).body as AgentItemBody.Question

        assertNull(
            agentQuestionAnswers(
                singleBody.questions,
                selected = mapOf("q1" to linkedSetOf("o1", "o2")),
                typed = emptyMap(),
            ),
        )
        assertEquals(
            listOf(AgentQuestionAnswer("q1", listOf("o1", "o2"), null)),
            agentQuestionAnswers(
                multiBody.questions,
                selected = mapOf("q1" to linkedSetOf("o1", "o2")),
                typed = emptyMap(),
            ),
        )

        val sent = mutableListOf<AgentRequest>()
        val actions = AgentItemActions(agentName = "Agent", enabled = true, onSend = { sent += it })
        val invalidGiven = listOf(AgentQuestionAnswer("q1", listOf("o1", "o2"), null))
        assertFalse(
            sendAnswers(singleBody, invalidGiven, { _, _ -> "bad" }, actions, emptyMap()),
        )
        assertEquals(emptyList<AgentRequest>(), sent)

        val validGiven = listOf(AgentQuestionAnswer("q1", listOf("o1"), null))
        assertTrue(
            sendAnswers(singleBody, validGiven, { _, _ -> "Private Prod Key" }, actions, emptyMap()),
        )
        assertEquals(1, sent.size)
    }

    /** A sent answer names the questions that asked for a secret, so the send can refuse a key in any other field. */
    @Test
    fun sentAnswerNamesItsSecretQuestions() {
        val sent = mutableListOf<AgentRequest>()
        val actions =
            AgentItemActions(
                agentName = "Agent",
                enabled = true,
                onSend = { sent += it },
                onSendSecret = { request, _ -> sent.add(request) },
            )
        val given = listOf(AgentQuestionAnswer("q1", listOf("o1"), null))
        for (secret in listOf(false, true)) {
            val body = questionItem(secret, multiple = false, allowText = false).body as AgentItemBody.Question
            assertTrue(sendAnswers(body, given, { _, _ -> "Answered" }, actions, emptyMap()))
        }
        val secretIds = sent.map { (it as AgentRequest.Questions).secretQuestionIds }
        assertEquals(listOf(emptySet(), setOf("q1")), secretIds)
    }

    /** Two rapid clicks on options in a multiple-choice question before recomposition retain both selections. */
    @Test
    fun rapidMultipleChoiceTapsBeforeRecompositionRetainBothOptions() {
        val multiItem = questionItem(secret = false, multiple = true, allowText = false)
        val asked = (multiItem.body as AgentItemBody.Question).questions.single()
        val state = QuestionSelectionState().apply { reconcile(listOf(asked)) }
        state.update(asked, "o1")
        state.update(asked, "o2")
        assertEquals(setOf("o1", "o2"), state.selected[asked.id])
        state.update(asked, "o1")
        assertEquals(setOf("o2"), state.selected[asked.id])
        state.update(asked, "o2")
        assertFalse(asked.id in state.selected)

        val sent = mutableListOf<AgentRequest.Questions>()
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentQuestionCard(
                    item = multiItem,
                    actions =
                        AgentItemActions(
                            agentName = "Agent",
                            enabled = true,
                            onSend = { sent += it as AgentRequest.Questions },
                        ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            // Invoke both option callbacks back-to-back without advancing composition frames in between.
            composeRule.onNodeWithText("Private Prod Key").performSemanticsAction(SemanticsActions.OnClick)
            composeRule.onNodeWithText("Staging Key").performSemanticsAction(SemanticsActions.OnClick)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        val sendLabel = composeRule.activity.getString(R.string.agent_question_send)
        composeRule.onNodeWithText(sendLabel).assertIsEnabled().performClick()
        val submitted = sent.single()
        assertEquals(listOf("o1", "o2"), submitted.answers.single().optionIds)
    }

    private fun questionItem(
        secret: Boolean,
        multiple: Boolean,
        allowText: Boolean,
        options: List<AgentQuestionOption> =
            listOf(
                AgentQuestionOption("o1", "Private Prod Key", null),
                AgentQuestionOption("o2", "Staging Key", null),
            ),
    ): AgentItem =
        AgentItem(
            rowId = "row-q-reconcile",
            agentPubkeyHex = "aa".repeat(32),
            version = 1L,
            state = AgentItemState.Waiting,
            title = "Select key",
            text = "Choose environment",
            itemId = "item-q-1",
            session = "sess-1",
            turn = "turn-1",
            body =
                AgentItemBody.Question(
                    answerViaMessage = false,
                    questions =
                        listOf(
                            AgentQuestion(
                                id = "q1",
                                header = "Environment",
                                text = "Which key should be used?",
                                options = options,
                                multiple = multiple,
                                allowText = allowText,
                                secret = secret,
                            ),
                        ),
                    answers = null,
                ),
        )
}
