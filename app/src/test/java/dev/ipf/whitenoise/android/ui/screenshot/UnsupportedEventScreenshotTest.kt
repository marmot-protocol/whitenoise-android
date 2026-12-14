package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.UnsupportedEventSummary
import dev.ipf.whitenoise.android.core.UnsupportedEventTag
import dev.ipf.whitenoise.android.ui.conversation.UnsupportedEventCardLayout
import dev.ipf.whitenoise.android.ui.conversation.UnsupportedEventDetailsBody
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for the unsupported timeline event fallback card and inert details sheet (#5158). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class UnsupportedEventScreenshotTest : ShotsComposeV2Test() {
    @Test
    fun unsupportedEventRowLight() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface {
                    Box(Modifier.padding(vertical = 12.dp)) {
                        UnsupportedEventCardLayout(
                            summary = sampleSummary(),
                            mine = false,
                            senderName = "Alex",
                            timeLabel = "14:22",
                            onViewDetails = {},
                        )
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/unsupported_event_row_light.png")
    }

    @Test
    fun unsupportedEventDetailsLight() {
        captureDetails("unsupported_event_details_light.png", dark = false, amoled = false, rtl = false)
    }

    @Test
    fun unsupportedEventDetailsAmoledRtl() {
        captureDetails("unsupported_event_details_amoled_rtl.png", dark = true, amoled = true, rtl = true)
    }

    private fun captureDetails(
        fileName: String,
        dark: Boolean,
        amoled: Boolean,
        rtl: Boolean,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                    Surface {
                        UnsupportedEventDetailsBody(
                            summary = sampleSummary(),
                            eventIdHex = "e4c89f1b2a7d60419e82f3a1c5b7d904e4c89f1b2a7d60419e82f3a1c5b7d904",
                            senderName = "Alex",
                            onCopy = {},
                            onClose = {},
                        )
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$fileName")
    }

    private fun sampleSummary(): UnsupportedEventSummary =
        UnsupportedEventSummary(
            kind = 31922uL,
            label = "Team design sync — Tuesday 10:00 UTC",
            detailsContent = "Calendar event: Team design sync. Bring updated protocol notes.",
            detailsContentTruncated = false,
            tags =
                listOf(
                    UnsupportedEventTag("title", "Team design sync — Tuesday 10:00 UTC"),
                    UnsupportedEventTag("start", "2026-12-15"),
                    UnsupportedEventTag("location", "Main room"),
                ),
            omittedTagCount = 0,
        )
}
