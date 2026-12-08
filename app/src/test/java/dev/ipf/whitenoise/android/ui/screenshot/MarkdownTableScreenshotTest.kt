package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownAlignmentFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Content-sized Markdown table columns (#3562): asymmetric widths, wrapped rows and shared column
 * boundaries across a ragged row, captured in message bubbles.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownTableScreenshotTest : ShotsComposeV2Test() {
    /** A light incoming bubble keeps short columns compact and wraps only the paragraph column. */
    @Test fun bubbleTableLight() = captureBubble("light")

    /** Large RTL text mirrors the columns and wraps every column inside a narrow bubble. */
    @Test fun bubbleTableLargeRtl() = captureBubble("large_rtl", scale = 1.5f, rtl = true)

    private fun captureBubble(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                Surface(Modifier.testTag(TAG)) {
                    Box(Modifier.padding(16.dp)) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.width(280.dp),
                        ) {
                            MarkdownMessageBody(document = document(), modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/markdown_table_bubble_$name.png")
    }

    private companion object {
        const val TAG = "markdown-table-fixture"
        const val SOURCE =
            "| # | Task | Owner | Hours |\n| --- | --- | :---: | ---: |\n" +
                "| 1 | Draft the release notes and confirm every *linked* issue is closed | Ana | 3 |\n" +
                "| 2 | Verify `checksums` | Bo | 12 |\n| 3 | Publish |"

        fun cell(text: String) = MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text(text)))

        fun document() =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Table(
                            alignments =
                                listOf(
                                    MarkdownAlignmentFfi.NONE,
                                    MarkdownAlignmentFfi.NONE,
                                    MarkdownAlignmentFfi.CENTER,
                                    MarkdownAlignmentFfi.RIGHT,
                                ),
                            header = listOf(cell("#"), cell("Task"), cell("Owner"), cell("Hours")),
                            rows =
                                listOf(
                                    listOf(
                                        cell("1"),
                                        MarkdownTableCellFfi(
                                            listOf(
                                                MarkdownInlineFfi.Text("Draft the release notes and confirm every "),
                                                MarkdownInlineFfi.Emph(listOf(MarkdownInlineFfi.Text("linked"))),
                                                MarkdownInlineFfi.Text(" issue is closed"),
                                            ),
                                        ),
                                        cell("Ana"),
                                        cell("3"),
                                    ),
                                    listOf(
                                        cell("2"),
                                        MarkdownTableCellFfi(
                                            listOf(
                                                MarkdownInlineFfi.Text("Verify "),
                                                MarkdownInlineFfi.Code("checksums"),
                                            ),
                                        ),
                                        cell("Bo"),
                                        cell("12"),
                                    ),
                                    listOf(cell("3"), cell("Publish")),
                                ),
                        ),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
    }
}
