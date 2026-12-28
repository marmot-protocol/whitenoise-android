package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.ui.MARKDOWN_MATH_COPY_TAG
import dev.ipf.whitenoise.android.ui.MARKDOWN_MATH_TYPESET_TAG
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    /** The typeset formula pans to the start edge and stops beside the copy button. */
    @Test
    fun overflowingMathFadesBesideCopy() {
        val formula = """x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a} + \frac{n(n+1)(2n+1)}{6}"""
        val doc = MarkdownDocumentFfi(listOf(MarkdownBlockFfi.MathBlock(formula)), false, byteArrayOf())
        composeRule.setThemedSurface(ShotsLook.DarkLargeRtl) {
            MarkdownMessageBody(doc, Modifier.width(240.dp))
        }
        val block = composeRule.onNodeWithTag(MARKDOWN_MATH_TYPESET_TAG)
        val copy = composeRule.onNodeWithTag(MARKDOWN_MATH_COPY_TAG)
        val scroll = composeRule.onNode(hasScrollAction(), useUnmergedTree = true)
        val range = scroll.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range.maxValue() > 0f)
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { action ->
            assertTrue(action(range.maxValue() / 2f, 0f))
        }
        composeRule.waitForIdle()
        val viewport = scroll.fetchSemanticsNode().boundsInRoot
        assertEquals(block.fetchSemanticsNode().boundsInRoot.left, viewport.left, 0.1f)
        assertEquals(copy.fetchSemanticsNode().boundsInRoot.left, viewport.right, 0.1f)
        block.captureRoboImage("src/test/snapshots/markdown_math_dark_narrow_large_middle.png")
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
