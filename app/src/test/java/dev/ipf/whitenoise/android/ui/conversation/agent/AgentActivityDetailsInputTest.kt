package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies current Agent activity tool details preserve large JSON inputs intact without legacy truncation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentActivityDetailsInputTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** A 20,000-character tool input reaches the expanded detail view intact and remains valid pretty JSON. */
    @Test
    fun largeToolInputReachesCurrentDetailViewIntact() {
        val largeInput = JSONObject().put("payload", "j".repeat(20_000))
        val tool =
            AgentItemBodyParser.parse(
                JSONObject()
                    .put("type", "tool")
                    .put("body", JSONObject().put("kind", "command").put("input", largeInput)),
            ) as AgentItemBody.Tool
        val item =
            AgentItem(
                rowId = "row-large-input",
                agentPubkeyHex = "aa".repeat(32),
                version = 1L,
                state = AgentItemState.Done,
                title = "Run command",
                text = "Ran command",
                itemId = "item-large-input",
                session = "sess-1",
                turn = "turn-1",
                body = tool,
            )

        composeRule.setContent {
            WhiteNoiseTheme {
                AgentActivityDetails(item = item)
            }
        }

        composeRule.onNodeWithText(largeInput.toString(2)).assertExists()
    }
}
