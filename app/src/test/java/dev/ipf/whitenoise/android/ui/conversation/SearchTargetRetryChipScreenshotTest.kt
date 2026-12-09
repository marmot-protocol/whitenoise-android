package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The Retry offered when a global-search result's window could not load (#1945), across themes and RTL. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class SearchTargetRetryChipScreenshotTest : ShotsComposeV2Test() {
    @Test fun light() = capture("light")

    @Test fun dark() = capture("dark", dark = true)

    @Test fun amoled() = capture("amoled", dark = true, amoled = true)

    /** Right-to-left at double font scale on a narrow screen. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun largeRtl() = capture("large_rtl", largeRtl = true)

    /** Tapping the chip retries, and it meets the minimum touch height. */
    @Test fun tapRetriesAndMeetsTheTouchTarget() {
        var retries = 0
        composeRule.setContent { WhiteNoiseTheme { SearchTargetRetryChip(onRetry = { retries++ }) } }
        composeRule.onNodeWithTag(SEARCH_TARGET_RETRY_CHIP_TAG).assertHeightIsAtLeast(48.dp).performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(Modifier.width(if (largeRtl) 320.dp else 360.dp).testTag("retry-host")) {
                    Box(Modifier.padding(16.dp), contentAlignment = Alignment.BottomEnd) {
                        SearchTargetRetryChip(onRetry = {})
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("retry-host").captureRoboImage("src/test/snapshots/search_target_retry_$name.png")
    }
}
