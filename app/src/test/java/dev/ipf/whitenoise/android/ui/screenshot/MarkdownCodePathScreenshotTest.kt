package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.whitenoise.android.ui.MARKDOWN_CODE_CONTENT_INSET
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.mdCodeBlock
import dev.ipf.whitenoise.android.ui.mdDoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Measures the native code leaf while capturing the constrained production Markdown renderer. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownCodePathScreenshotTest : ShotsComposeV2Test() {
    /** Fenced paths keep source line boundaries and expose their complete endings. */
    @Test fun codePathsNarrowLight() = capture("narrow_light")

    /** The edge fade masks code text on a dark background as the source pans. */
    @Test fun codePathsNarrowDark() = capture("narrow_dark", ShotsLook.Dark)

    /** Indented Unicode code remains reachable beside RTL prose at twice the app's font size. */
    @Test fun codePathsNarrowLargeRtl() {
        capture("narrow_large_rtl", ShotsLook.LargeRtl, MarkdownCodeBlockKindFfi.INDENTED)
    }

    /** A viewport exactly as wide as the measured source and insets needs neither scroll nor fade. */
    @Test fun codePathJustFits() {
        val content = "./src/main/Document.kt"
        composeRule.setThemedSurface(ShotsLook.Light) {
            val style =
                MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    textDirection = TextDirection.Ltr,
                )
            val textWidth = rememberTextMeasurer().measure(content, style, softWrap = false).size.width
            val width = with(LocalDensity.current) { (textWidth + 2 * MARKDOWN_CODE_CONTENT_INSET.roundToPx()).toDp() }
            MarkdownMessageBody(mdDoc(mdCodeBlock(content = content)), Modifier.width(width).testTag("fitting-code"))
        }
        composeRule.waitForIdle()
        val leaf = composeRule.onNodeWithText(content).fetchSemanticsNode()
        val range = leaf.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
        assertEquals(0f, range?.maxValue() ?: 0f, 0.1f)
        composeRule
            .onNodeWithTag("fitting-code")
            .captureRoboImage("src/test/snapshots/markdown_code_paths_just_fits.png")
    }

    /** Checks authored text, measured lines and accessible overflow before and after scrolling. */
    @Suppress("LongMethod") // The rendered fixture and its before/after geometry share one Compose lifetime.
    private fun capture(
        name: String,
        look: ShotsLook = ShotsLook.Light,
        kind: MarkdownCodeBlockKindFfi = MarkdownCodeBlockKindFfi.FENCED,
    ) {
        val leadingPath =
            if (look.rtl) {
                "/项目_\uD83D\uDE00_ملف_very_long_filename_document.md"
            } else {
                "/very_long_filename_without_spaces_example_document.md"
            }
        val content = leadingPath + "\n" + "directory/very_long_filename_without_spaces_example_document.md"
        var codeLayout: TextLayoutResult? = null
        composeRule.setThemedSurface(look) {
            Box(Modifier.width(240.dp).padding(12.dp).testTag("code-path-fixture")) {
                MarkdownMessageBody(
                    document = mdDoc(mdCodeBlock(content = content, kind = kind)),
                    onSelectableTextLayoutChanged = { _, layout, _ ->
                        if (layout != null) codeLayout = layout
                    },
                )
            }
        }
        composeRule.waitForIdle()
        val fixture = composeRule.onNodeWithTag("code-path-fixture")
        fixture.captureRoboImage("src/test/snapshots/markdown_code_paths_$name.png")
        composeRule.runOnIdle {
            assertNotNull("The real code leaf must report its measured layout", codeLayout)
            val layout = requireNotNull(codeLayout)
            assertSourceLayout(layout, content)
            assertTrue(
                "Code overflow must not widen its surrounding surface",
                fixture.fetchSemanticsNode().size.width <= 240,
            )
        }
        val node = composeRule.onNodeWithText(content)
        val range = node.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue("Every clipped path must be reachable", range.maxValue() > 0f)
        node.performSemanticsAction(SemanticsActions.ScrollBy) { action ->
            assertTrue(action(range.maxValue() / 2f, 0f))
        }
        composeRule.waitForIdle()
        assertTrue(range.value() > 0f && range.value() < range.maxValue())
        fixture.captureRoboImage("src/test/snapshots/markdown_code_paths_${name}_middle.png")
        node.performSemanticsAction(SemanticsActions.ScrollBy) { action ->
            assertTrue(action(if (range.reverseScrolling) -range.maxValue() else range.maxValue(), 0f))
        }
        composeRule.waitForIdle()
        assertEquals("The complete line ending must be reachable", range.maxValue(), range.value(), 1f)
        fixture.captureRoboImage("src/test/snapshots/markdown_code_paths_${name}_end.png")
    }

    private fun assertSourceLayout(
        layout: TextLayoutResult,
        content: String,
    ) {
        assertEquals("Code display must preserve authored characters", content, layout.layoutInput.text.text)
        assertEquals("Only the explicit source newline may break these paths", 2, layout.lineCount)
        assertEquals(
            "RTL surroundings must not move the leading slash to the path's end",
            0f,
            layout.getBoundingBox(0).left,
            0.1f,
        )
    }
}
