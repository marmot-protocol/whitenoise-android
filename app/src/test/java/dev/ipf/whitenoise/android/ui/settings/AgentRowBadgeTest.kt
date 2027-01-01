package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentSummary
import dev.ipf.whitenoise.android.ui.common.AGENT_ACCOUNT_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The agent badge of an agent that the bounded store of observed agents no longer holds, as here where it is empty. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AgentRowBadgeTest {
    @get:Rule val composeRule = createComposeRule()

    /** Everyone in the list of agents carries the badge. */
    @Test
    fun aListedAgentHasTheBadge() =
        showsTheBadge {
            AgentListRow(
                agent = AgentDirectoryEntry(AGENT, mine = false, chats = emptyList()),
                title = "Claude",
                summary = AgentSummary.CanAsk,
                index = 0,
                count = 1,
                pictureUrl = null,
                onClick = {},
            )
        }

    /** So does the agent on its own page. */
    @Test
    fun theAgentOnItsPageHasTheBadge() =
        showsTheBadge {
            AgentIdentityRow(AGENT, "Claude", shortKey = null, offline = false, pictureUrl = null, onClick = {})
        }

    /** Shows [row] and looks for the badge in it. */
    private fun showsTheBadge(row: @Composable () -> Unit) {
        composeRule.setUiOtherContent { row() }
        composeRule.onNode(hasTestTag(AGENT_ACCOUNT_BADGE_TEST_TAG), useUnmergedTree = true).assertIsDisplayed()
    }

    private companion object {
        val AGENT = "ab".repeat(32)
    }
}
