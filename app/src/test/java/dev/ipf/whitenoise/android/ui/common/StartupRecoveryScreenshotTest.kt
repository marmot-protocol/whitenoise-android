package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Startup loading/failure geometry with deterministic native-safe display records. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class StartupRecoveryScreenshotTest : ShotsComposeTest() {
    @Test fun loadingLight() = capture("loading_light", loading = true)

    @Test fun failureLight() = capture("failure_light")

    @Test fun failureDark() = capture("failure_dark", dark = true)

    @Test fun failureAmoled() = capture("failure_amoled", dark = true, amoled = true)

    /** Wide startup pane retains the 520 dp content bound. */
    @Test
    @Config(qualifiers = "en-w1000dp-h780dp-mdpi")
    fun tablet() = capture("tablet")

    /** Large RTL text can grow within the scrollable pane. */
    @Test fun rtlLargeText() = capture("rtl_200", rtl = true, scale = 2f)

    /** Terminal failures retain diagnostics without a misleading retry action. */
    @Test fun terminal() = capture("terminal", retryable = false)

    /** A short landscape frame leaves recovery controls reachable by scrolling. */
    @Test
    @Config(qualifiers = "en-w780dp-h360dp-mdpi")
    fun shortWindow() = capture("short_200", scale = 2f)

    /** Diagnostic builds explain the local payload beside the explicit share action. */
    @Test fun diagnosticLight() = capture("diagnostic_light", diagnostics = true)

    @Test fun diagnosticDark() = capture("diagnostic_dark", dark = true, diagnostics = true)

    @Test fun diagnosticRtlLarge() = capture("diagnostic_rtl_200", rtl = true, scale = 2f, diagnostics = true)

    /** Captures visuals only; no bootstrap or profile selection is simulated by this renderer. */
    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        loading: Boolean = false,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
        retryable: Boolean = true,
        diagnostics: Boolean = false,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                if (loading) {
                    StartupLoadingScreen()
                } else {
                    StartupFailureScreen(
                        title = "White Noise couldn't start",
                        error =
                            ErrorPresentation(
                                AppText.Plain("Startup is taking longer than expected. Please try again."),
                                "operation=APP_BOOTSTRAP_TIMEOUT",
                                retryable,
                            ),
                        onShareDiagnostics =
                            if (diagnostics) {
                                {}
                            } else {
                                null
                            },
                        onRetry = {},
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/startup_recovery_$name.png")
    }
}
