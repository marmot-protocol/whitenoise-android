package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogSurface
import dev.ipf.whitenoise.android.ui.settings.AuditUploadConsentContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AuditUploadConsentScreenshotTest : ShotsComposeTest() {
    @Test fun light() = render("light", false)

    /** Audit-upload consent keeps both actions usable with large text and RTL layout. */
    @Test fun largeRtl() = render("large_rtl", true, 1.6f, LayoutDirection.Rtl)

    @Test
    @Config(qualifiers = "en-w360dp-h1200dp-mdpi")
    fun tallWindowUsesSpareHeight() {
        render("tall_light", false, fontScale = 1.2f)
        val surface = composeRule.onNodeWithTag("audit.consent.surface").fetchSemanticsNode()
        assertTrue(
            "Consent height ${surface.boundsInRoot.height} should exceed the old cap",
            surface.boundsInRoot.height > 640f,
        )
        val disclosure = composeRule.onNodeWithTag("audit.consent.disclosure").fetchSemanticsNode()
        assertEquals(0f, disclosure.config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
    }

    private fun render(
        name: String?,
        dark: Boolean,
        fontScale: Float = 1f,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) {
        var confirmations = 0
        var cancellations = 0
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, fontScale),
                LocalLayoutDirection provides direction,
            ) {
                WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                    WhiteNoiseDialogSurface(Modifier.testTag("audit.consent.surface")) {
                        AuditUploadConsentContent(onDismiss = { cancellations++ }, onConfirm = { confirmations++ })
                    }
                }
            }
        }
        composeRule.onNodeWithText("Share diagnostic logs").assertIsDisplayed()
        composeRule.onNodeWithText("What is shared:", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("sensitive", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("eligible stored logs may also upload", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Never shared:", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Turning it off:", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("here or uploaded, stay", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("audit.consent.actions").assertIsDisplayed()
        composeRule.onNodeWithText("Enable automatic sharing").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        if (name != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/audit_upload_consent_$name.png")
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(0, confirmations)
        assertEquals(1, cancellations)
        composeRule.onNodeWithText("Enable automatic sharing").performClick()
        assertEquals(1, confirmations)
    }
}
