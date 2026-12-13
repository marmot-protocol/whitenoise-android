package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.MAX_AGENT_LABEL_LENGTH
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies AgentApprovalCard disables choices whose labels were truncated during parsing so hidden trailing
 * scope text can never be approved blindly, while intact choices remain actionable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentApprovalTruncationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Over-limit approval choices stay disabled while intact allow and deny choices work normally. */
    @Test
    fun truncatedApprovalChoiceCannotSubmitWhileIntactChoicesRemainActionable() {
        val overLimitLabel = "Allow command " + "x".repeat(MAX_AGENT_LABEL_LENGTH) + " for every repo"
        val body =
            AgentItemBodyParser.parse(
                JSONObject()
                    .put("type", "approval")
                    .put(
                        "body",
                        JSONObject().put(
                            "choices",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "allow_wide")
                                        .put("label", overLimitLabel)
                                        .put("effect", "allow"),
                                ).put(
                                    JSONObject()
                                        .put("id", "allow_once")
                                        .put("label", "Allow once")
                                        .put("effect", "allow"),
                                ).put(
                                    JSONObject()
                                        .put("id", "deny")
                                        .put("label", "Deny")
                                        .put("effect", "deny"),
                                ),
                        ),
                    ),
            ) as AgentItemBody.Approval

        val truncatedChoice = body.choices[0]
        assertTrue(truncatedChoice.labelTruncated)
        assertFalse(body.choices[1].labelTruncated)
        assertFalse(body.choices[2].labelTruncated)

        val sent = mutableListOf<AgentRequest>()
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentApprovalCard(
                    item = approvalItem(body),
                    actions = AgentItemActions(agentName = "Codex", enabled = true, onSend = { sent += it }),
                )
            }
        }

        composeRule.onNodeWithText(truncatedChoice.label).assertIsNotEnabled().performClick()
        assertEquals(emptyList<AgentRequest>(), sent)

        composeRule.onNodeWithText("Deny").assertIsEnabled()
        composeRule.onNodeWithText("Allow once").assertIsEnabled().performClick()
        assertEquals(listOf(AgentRequest.Choice("allow_once", "Allow once")), sent)
    }

    /** When the only allowing choice is truncated, it stays disabled while Deny remains actionable. */
    @Test
    fun soleTruncatedAllowChoiceCannotBeSubmittedWhileDenyStaysEnabled() {
        val overLimitLabel = "Allow forever " + "y".repeat(MAX_AGENT_LABEL_LENGTH) + " everywhere"
        val body =
            AgentItemBodyParser.parse(
                JSONObject()
                    .put("type", "approval")
                    .put(
                        "body",
                        JSONObject().put(
                            "choices",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "allow_forever")
                                        .put("label", overLimitLabel)
                                        .put("effect", "allow"),
                                ).put(
                                    JSONObject()
                                        .put("id", "deny")
                                        .put("label", "Deny")
                                        .put("effect", "deny"),
                                ),
                        ),
                    ),
            ) as AgentItemBody.Approval

        val sent = mutableListOf<AgentRequest>()
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentApprovalCard(
                    item = approvalItem(body),
                    actions = AgentItemActions(agentName = "Codex", enabled = true, onSend = { sent += it }),
                )
            }
        }

        composeRule.onNodeWithText(body.choices[0].label).assertIsNotEnabled().performClick()
        assertEquals(emptyList<AgentRequest>(), sent)

        composeRule.onNodeWithText("Deny").assertIsEnabled().performClick()
        assertEquals(listOf(AgentRequest.Choice("deny", "Deny")), sent)
    }

    private fun approvalItem(body: AgentItemBody.Approval): AgentItem =
        AgentItem(
            rowId = "row-approval-trunc",
            agentPubkeyHex = "aa".repeat(32),
            version = 1L,
            state = AgentItemState.Waiting,
            title = "Approve command",
            text = "rm -rf build/",
            itemId = "item-approval-1",
            session = "sess-1",
            turn = "turn-1",
            body = body,
        )
}
