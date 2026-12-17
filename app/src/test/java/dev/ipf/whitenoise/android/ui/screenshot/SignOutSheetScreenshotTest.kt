package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SignOutSheet
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The sign-out sheet says text drafts stay and unsent voice messages are deleted (#4890). */
@Config(qualifiers = "en-w360dp-h780dp-xhdpi")
class SignOutSheetScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The sheet says text drafts stay and unsent voice messages are deleted. */
    @Test fun signOutSheetLight() {
        render(darkTheme = false)
        composeRule.onNodeWithText(context.getString(R.string.sign_out_sheet_stays_body)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.sign_out_sheet_changes_body)).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/settings_sign_out_sheet_light.png")
    }

    /** The longer copy still wraps inside the sheet at a large font, mirrored, in dark. */
    @Test fun signOutSheetDarkLargeRtl() {
        render(darkTheme = true, rtl = true, fontScale = 1.5f)
        captureScreenRoboImage("src/test/snapshots/settings_sign_out_sheet_dark_large_rtl.png")
    }

    /** Shows the sign-out sheet open in the requested theme, direction and font scale. */
    private fun render(
        darkTheme: Boolean,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = darkTheme,
                fontScale = fontScale,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                SignOutSheet(onConfirm = {}, onDismiss = {})
            }
        }
        composeRule.waitForIdle()
    }
}
