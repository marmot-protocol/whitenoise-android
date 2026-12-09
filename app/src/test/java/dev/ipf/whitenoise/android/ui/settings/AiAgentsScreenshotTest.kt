package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MemberRefFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Deterministic visual coverage for agent key review; AiAgentsScreenScreenshotTest covers the AI agents screen. */
@Config(qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
class AiAgentsScreenshotTest : ShotsComposeTest() {
    /** The full reference stays readable on AMOLED after a public key is checked. */
    @Test fun checkedAgentKey() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                AgentKeyReviewScreen(
                    ownAccountId = "own",
                    normalizeReference = { MemberRefFfi("agent", "agent", TEST_NPUB) },
                    onBack = {},
                    onOpenProfile = {},
                )
            }
        }
        composeRule.onNodeWithTag("ai_agents.key_input").performTextReplacement(TEST_NPUB)
        composeRule.onNodeWithTag("ai_agents.key_action").performClick()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/ai_agents_checked_key_amoled.png")
    }

    companion object {
        private val TEST_NPUB = "npub1" + "a".repeat(58)
    }
}
