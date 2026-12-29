package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import org.junit.Test
import org.robolectric.annotation.Config

/** Connect your agent before an account exists, in light, AMOLED and RTL at font scale 2.0. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class FirstRunAgentPageScreenshotTest : ShotsComposeTest() {
    @Test fun light() = capture("first_run_agent_light", ShotsLook(darkTheme = false))

    @Test fun amoled() = capture("first_run_agent_amoled", ShotsLook(darkTheme = true, amoled = true))

    @Test fun rtlLargeText() {
        capture("first_run_agent_rtl_200", ShotsLook(darkTheme = true, amoled = true, fontScale = 2f, rtl = true))
    }

    /** Records the page after checking that Share keeps a 48 dp touch target. */
    private fun capture(
        name: String,
        look: ShotsLook,
    ) {
        composeRule.setThemedContent(look) { FirstRunAgentPage(onBack = {}, onAction = {}) }
        composeRule
            .onNodeWithTag("ai_agents.share_setup_prompt")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
