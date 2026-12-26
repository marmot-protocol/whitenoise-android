package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.DevicePrivacyScreen
import dev.ipf.whitenoise.android.ui.settings.SETTINGS_QUANTUM_READY_FOOTER_TAG
import dev.ipf.whitenoise.android.ui.settings.privacyAppState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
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

    /** Readiness appears after the last Privacy & security control. */
    @Test
    fun privacySecurityQuantumSafeFooterAmoled() {
        capture("privacy_security_quantum_safe_footer_amoled", darkTheme = true, quantumSafeReady = true)
    }

    /** Renders the settings page and scrolls to the footer when present. */
    private fun capture(
        name: String,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        darkTheme: Boolean = false,
        quantumSafeReady: Boolean = false,
    ) {
        val state =
            privacyAppState(
                decision = UsageDiagnosticsDecisionFfi.GRANTED,
                preferencesName = "privacy-screenshot-$name",
                seedPreferences = { putBoolean("require_app_unlock", true) },
            )
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setContent {
            ShotsTheme(
                darkTheme = darkTheme,
                amoled = darkTheme,
                fontScale = fontScale,
                rtl = layoutDirection == LayoutDirection.Rtl,
            ) {
                DevicePrivacyScreen(
                    appState = state,
                    onBack = {},
                    onOpenDiagnostics = {},
                    credentialAvailableOverride = true,
                    quantumSafeReady = quantumSafeReady,
                    networkProxySummaryOverride = R.string.network_proxy_summary_off,
                )
            }
        }
        composeRule.waitForIdle()
        if (quantumSafeReady) {
            composeRule
                .onNodeWithTag("settings.list")
                .performScrollToNode(hasTestTag(SETTINGS_QUANTUM_READY_FOOTER_TAG))
            val footer = composeRule.onNodeWithTag(SETTINGS_QUANTUM_READY_FOOTER_TAG).assertIsDisplayed()
            val footerTop = footer.fetchSemanticsNode().boundsInRoot.top
            val diagnostics = composeRule.onNodeWithTag("privacy.diagnostics.group")
            assertTrue(diagnostics.fetchSemanticsNode().boundsInRoot.bottom <= footerTop)
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
