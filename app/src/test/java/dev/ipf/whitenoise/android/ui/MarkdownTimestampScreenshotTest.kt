package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownTimestampStyleFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownTimestampScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule(locale = Locale.US)

    /** Every timestamp style in the light theme, left to right. */
    @Test fun lightTimestamps() = capture("markdown_timestamps_light", LayoutDirection.Ltr)

    /** Every timestamp style in the dark theme, right to left, at a large font scale. */
    @Test fun darkLargeRtlTimestamps() = capture("markdown_timestamps_dark_large_rtl", LayoutDirection.Rtl)

    private fun capture(
        name: String,
        direction: LayoutDirection,
    ) {
        val rtl = direction == LayoutDirection.Rtl
        composeRule.setContent {
            ShotsTheme(darkTheme = rtl, fontScale = if (rtl) 1.6f else 1f, rtl = direction == LayoutDirection.Rtl) {
                Surface(Modifier.width(360.dp).testTag("timestamps")) {
                    Column(Modifier.padding(16.dp)) {
                        MarkdownTimestampStyleFfi.entries
                            .filter { it != MarkdownTimestampStyleFfi.RELATIVE }
                            .forEach { style ->
                                MarkdownTimestampText(
                                    markdownInlinesToAnnotatedString(
                                        listOf(MarkdownInlineFfi.Timestamp(-1, style)),
                                        SpanStyle(),
                                        SpanStyle(),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        MarkdownTimestampText(
                            buildAnnotatedString {
                                val token = "<t:0:R>"
                                appendInlineContent("markdown-timestamp-clock:" + token, "◷")
                                append(" 10 seconds ago")
                                addStringAnnotation(TIMESTAMP_TAG, token, 0, length)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("timestamps").captureRoboImage("src/test/snapshots/$name.png")
    }
}
