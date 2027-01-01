package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdStrong
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Verifies the native disclosure contract against Android's existing expandable renderer. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownNativeDetailsScreenshotTest : ShotsComposeV2Test() {
    /** Closed details expose their summary; expanding retains styled body and authored spacing. */
    @Test fun closedDetailsExpandOnTap() {
        render(open = false)
        composeRule.onNodeWithText("First paragraph").assertDoesNotExist()
        capture("markdown_native_details_collapsed.png")
        composeRule.onNodeWithText("Release details").performClick()
        composeRule.onNodeWithText("First paragraph").assertIsDisplayed()
        composeRule.onNodeWithText("Second paragraph").assertIsDisplayed()
        capture("markdown_native_details_expanded.png")
    }

    /** The native open flag is honored on first composition and can still be collapsed. */
    @Test fun initiallyOpenDetailsCanCollapse() {
        render(open = true)
        composeRule.onNodeWithText("First paragraph").assertIsDisplayed()
        composeRule.onNodeWithText("Release details").performClick()
        composeRule.onNodeWithText("First paragraph").assertDoesNotExist()
    }

    /** A screen reader hears a button that is collapsed or expanded, and what a tap does. */
    @Test fun detailsReportTheirExpandedState() {
        render(open = false)
        assertDisclosure(state = "Collapsed", action = "Show details")
        composeRule.onNodeWithText("Release details").performClick()
        assertDisclosure(state = "Expanded", action = "Hide details")
    }

    private fun assertDisclosure(
        state: String,
        action: String,
    ) {
        val summary = composeRule.onNodeWithText("Release details").fetchSemanticsNode().config
        assertEquals(Role.Button, summary.getOrNull(SemanticsProperties.Role))
        assertEquals(state, summary.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(action, summary[SemanticsActions.OnClick].label)
    }

    /** Renders a deterministic typed disclosure with extra source spacing between body paragraphs. */
    private fun render(open: Boolean) {
        val document =
            mdDoc(
                MarkdownBlockFfi.Details(
                    summary = listOf(mdStrong("Release details")),
                    open = open,
                    body = listOf(mdParagraph("First paragraph"), mdParagraph("Second paragraph")),
                    blankLinesBefore = byteArrayOf(0, 2),
                ),
            ).copy(blankLinesBefore = byteArrayOf(0))
        composeRule.setThemedSurface(modifier = Modifier.width(360.dp).testTag("native-details")) {
            MarkdownMessageBody(document)
        }
    }

    /** Captures the settled disclosure rather than an intermediate expansion animation. */
    private fun capture(name: String) {
        composeRule.onNodeWithTag("native-details").captureRoboImage("src/test/snapshots/$name")
    }
}
