package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.LookalikeMatch
import dev.ipf.whitenoise.android.core.LookalikeReason
import dev.ipf.whitenoise.android.core.LookalikeSeverity
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class LookalikeWarningBannerScreenshotTest : ShotsComposeTest() {
    @Test fun light() = capture("light")

    @Test fun dark() = capture("dark", dark = true)

    @Test fun amoled() = capture("amoled", dark = true, amoled = true)

    @Test
    @Config(qualifiers = "en-w360dp-h900dp-mdpi")
    fun rtlLargeText() = capture("rtl_200", dark = true, amoled = true, largeRtl = true)

    @Test fun picture() = capture("picture", picture = true)

    @Test
    @Config(qualifiers = "en-w360dp-h900dp-mdpi")
    fun pictureRtlLargeText() = capture("picture_rtl_200", dark = true, amoled = true, largeRtl = true, picture = true)

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        picture: Boolean = false,
    ) {
        var dismissals = 0
        val cautionReason = if (picture) LookalikeReason.ProfilePictureLookalike else LookalikeReason.NearMatch
        composeRule.setContent {
            ShotsTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                rtl = largeRtl,
            ) {
                Surface(modifier = Modifier.fillMaxWidth().testTag(CONTAINER_TAG)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin),
                        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section),
                    ) {
                        LookalikeWarningBanner(
                            match =
                                LookalikeMatch(
                                    matchedAccountIdHex = "11".repeat(32),
                                    matchedDisplayLabel = "Alice Smith",
                                    severity = LookalikeSeverity.High,
                                    reason = LookalikeReason.Homoglyph,
                                ),
                            onDismiss = { dismissals += 10 },
                        )
                        LookalikeWarningBanner(
                            match =
                                LookalikeMatch(
                                    matchedAccountIdHex = "22".repeat(32),
                                    matchedDisplayLabel = "Satoshi",
                                    severity = LookalikeSeverity.Caution,
                                    reason = cautionReason,
                                ),
                            onDismiss = { dismissals++ },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithText("Possible impersonator").assertIsDisplayed()
        composeRule.onNodeWithText(if (picture) "Similar profile picture" else "Similar name").assertIsDisplayed()
        composeRule.onAllNodesWithTag(LOOKALIKE_WARNING_DISMISS_TAG).assertCountEquals(1)
        composeRule
            .onNodeWithTag(CONTAINER_TAG)
            .captureRoboImage("src/test/snapshots/lookalike_warning_banner_$name.png")
        composeRule.onNodeWithTag(LOOKALIKE_WARNING_DISMISS_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    private companion object {
        const val CONTAINER_TAG = "lookalike-warning-banner-fixture"
    }
}
