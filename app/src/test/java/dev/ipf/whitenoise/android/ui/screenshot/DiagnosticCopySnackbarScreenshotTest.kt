package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSnackbarHost
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual and accessibility contract for privacy-safe diagnostic Copy (#1892). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class DiagnosticCopySnackbarScreenshotTest : ShotsComposeV2Test() {
    @Test fun lightNormalText() = capture(fontScale = 1f, fileSuffix = "light")

    /** Both diagnostic actions remain reachable at 200% text in RTL. */
    @Test fun largeRtl() = capture(fontScale = 2f, fileSuffix = "large_rtl", rtl = true)

    /** Copy leaves the diagnostic visible, while the explicit Dismiss control closes it. */
    @Test fun copyAndDismissAreIndependent() {
        capture(fontScale = 1f, fileSuffix = "light")
        composeRule.onNodeWithContentDescription("Copy").performClick()
        composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("Copy").assertDoesNotExist()
    }

    /** The new control keeps the existing horizontal swipe dismissal. */
    @Test fun swipeStillDismisses() {
        capture(fontScale = 1f, fileSuffix = "light")
        composeRule.onNodeWithContentDescription("Copy").performTouchInput { swipeLeft() }
        composeRule.onNodeWithContentDescription("Dismiss").assertDoesNotExist()
    }

    /** Renders the copyable diagnostic snackbar at [fontScale] and captures its snapshot. */
    private fun capture(
        fontScale: Float,
        fileSuffix: String,
        rtl: Boolean = false,
    ) {
        composeRule.setScaledSurface(
            look = ShotsLook(fontScale = fontScale, rtl = rtl),
            modifier = Modifier.fillMaxSize().testTag(SCREEN_TAG),
        ) {
            val hostState = remember { SnackbarHostState() }
            val message =
                listOf(
                    stringResource(R.string.media_couldnt_open),
                    stringResource(R.string.error_try_again),
                ).joinToString("\n")
            LaunchedEffect(hostState) {
                hostState.showSnackbar(
                    ToastSnackbarVisuals(
                        message = message,
                        copyable = true,
                        copyText =
                            "White Noise error report\n" +
                                "operation=MEDIA_LIBRARY_FILE_OPEN\n" +
                                "error=IO",
                    ),
                )
            }
            Box(modifier = Modifier.fillMaxSize()) {
                WhiteNoiseSnackbarHost(
                    hostState = hostState,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }
        composeRule.onNodeWithContentDescription("Copy").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed()
        composeRule
            .onNodeWithTag(SCREEN_TAG)
            .captureRoboImage("src/test/snapshots/diagnostic_copy_snackbar_$fileSuffix.png")
    }

    private companion object {
        const val SCREEN_TAG = "diagnostic-copy-snackbar-screen"
    }
}
