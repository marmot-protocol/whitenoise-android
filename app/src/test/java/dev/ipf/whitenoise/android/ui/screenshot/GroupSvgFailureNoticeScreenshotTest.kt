package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSnackbarHost
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupSvgFailureNoticeScreenshotTest : ShotsComposeTest() {
    @Test fun light() = capture("light", dark = false)

    /** Dark, right to left, at double font scale in a narrower window. */
    @Test fun largeRtl() = capture("large_rtl", dark = true, largeRtl = true)

    /** Renders the rejected-SVG notice in the requested theme and direction and records its baseline. */
    private fun capture(
        suffix: String,
        dark: Boolean,
        largeRtl: Boolean = false,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val message =
            context.getString(R.string.toast_couldnt_prepare_image) + "\n" +
                context.getString(R.string.group_svg_rejected_detail)
        composeRule.setContent {
            val host = remember { SnackbarHostState() }
            LaunchedEffect(host) {
                host.showSnackbar(
                    ToastSnackbarVisuals(
                        message = message,
                        copyable = true,
                        copyText = "operation=GROUP_IMAGE_PREPARE",
                    ),
                )
            }
            ShotsScaledTheme(
                darkTheme = dark,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(modifier = Modifier.width(if (largeRtl) 320.dp else 360.dp)) {
                    Box(Modifier.fillMaxSize()) {
                        WhiteNoiseSnackbarHost(
                            hostState = host,
                            modifier = Modifier.align(Alignment.TopCenter).testTag(TAG),
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/group_svg_failure_$suffix.png")
    }

    private companion object {
        const val TAG = "group_svg_failure"
    }
}
