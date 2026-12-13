package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for offline display-math typesetting across themes, narrow width, and large text (#5164). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownMathScreenshotTest : ShotsComposeV2Test() {
    @Test
    fun displayMathLight() {
        captureMath(
            fileName = "markdown_math_light.png",
            dark = false,
            widthDp = 340,
            fontScale = 1f,
        )
    }

    @Test
    fun displayMathDarkNarrowLargeFont() {
        captureMath(
            fileName = "markdown_math_dark_narrow_large.png",
            dark = true,
            widthDp = 240,
            fontScale = 2f,
        )
    }

    private fun captureMath(
        fileName: String,
        dark: Boolean,
        widthDp: Int,
        fontScale: Float,
    ) {
        val doc =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.MathBlock("""x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}"""),
                        MarkdownBlockFfi.MathBlock("""\sum_{i=1}^{n} i^2 = \frac{n(n+1)(2n+1)}{6}"""),
                        MarkdownBlockFfi.MathBlock(
                            """
                            \begin{aligned}
                            a^2 + b^2 &= c^2 \\
                            E &= mc^2
                            \end{aligned}
                            """.trimIndent(),
                        ),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(0, 1, 1),
            )
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
                WhiteNoiseTheme(darkTheme = dark) {
                    Surface {
                        Column(
                            modifier = Modifier.width(widthDp.dp).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            MarkdownMessageBody(document = doc)
                        }
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$fileName")
    }
}
