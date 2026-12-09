package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.ui.settings.DevicePrivacyScreen
import dev.ipf.whitenoise.android.ui.settings.privacyAppState
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.annotation.Config

/** Privacy & security with a device credential, the lock on (Auto-lock visible) and usage sharing granted. */
@Config(qualifiers = "w360dp-h900dp-mdpi")
class PrivacySecurityScreenScreenshotTest : ShotsComposeTest() {
    @Test fun privacySecurityLight() = capture("privacy_security_light")

    /** RTL at 200 %: wrapping subtitles and mirrored switches. */
    @Test fun privacySecurityRtlLargeFont() =
        capture(
            "privacy_security_rtl_large_font",
            fontScale = 2f,
            layoutDirection = LayoutDirection.Rtl,
        )

    private fun capture(
        name: String,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        val state =
            privacyAppState(
                decision = UsageDiagnosticsDecisionFfi.GRANTED,
                preferencesName = "privacy-screenshot-$name",
                seedPreferences = { putBoolean("require_app_unlock", true) },
            )
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = fontScale, rtl = layoutDirection == LayoutDirection.Rtl) {
                DevicePrivacyScreen(
                    appState = state,
                    onBack = {},
                    onOpenDiagnostics = {},
                    credentialAvailableOverride = true,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
