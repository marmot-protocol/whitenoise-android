package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.conversation.media.LocalMediaViewerBottomActionsClearance
import dev.ipf.whitenoise.android.ui.conversation.media.MEDIA_VIEWER_BOTTOM_CHROME_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.MEDIA_VIEWER_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** A missing album file keeps Forward visible with its translated recovery step. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MediaViewerForwardScreenshotTest : ShotsComposeTest() {
    /** Shows the icon-only bar and its temporary explanation on an AMOLED background. */
    @Test fun downloadNeededAmoled() = capture("amoled", dark = true)

    /** Checks the action size and temporary explanation with large text in a right-to-left layout. */
    @Test fun downloadNeededLargeRtl() = capture("light_rtl_200", dark = false, largeRtl = true)

    /** Renders the viewer controls with a missing album attachment. */
    private fun capture(
        name: String,
        dark: Boolean,
        largeRtl: Boolean = false,
    ) {
        val host = SnackbarHostState()
        var playbackClearance = 0.dp
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                MediaViewerFrame(
                    senderLabel = "Blair",
                    recordedAtLabel = "Jul 16, 2026, 3:45 PM",
                    onDismiss = {},
                    onSave = {},
                    onShare = {},
                    forwardBlockedReason = ForwardBlockedReason.UnavailableAttachment,
                    snackbarHostState = host,
                    pageCount = 2,
                ) {
                    val clearance = LocalMediaViewerBottomActionsClearance.current
                    SideEffect { playbackClearance = clearance }
                    Box(
                        Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .height(240.dp)
                            .background(Color(0xff315b7b)),
                    )
                }
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val reason = context.getString(R.string.forward_blocked_unavailable)
        composeRule.onNodeWithText(reason).assertDoesNotExist()
        val forward =
            composeRule
                .onNodeWithTag("conversation.media.viewer.forward")
                .assertIsDisplayed()
                .assert(hasStateDescription(reason))
        val bounds = forward.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
        val body = composeRule.onNodeWithTag(MEDIA_VIEWER_CONTENT_TAG).getUnclippedBoundsInRoot()
        val actions = composeRule.onNodeWithTag(MEDIA_VIEWER_BOTTOM_CHROME_TAG).getUnclippedBoundsInRoot()
        composeRule.runOnIdle { assertEquals(body.bottom - actions.top, playbackClearance) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/media_viewer_forward_download_$name.png")
        forward.performClick()
        val hint = composeRule.onNodeWithText(reason).assertIsDisplayed().getUnclippedBoundsInRoot()
        composeRule.runOnIdle {
            val visuals = host.currentSnackbarData?.visuals as? ToastSnackbarVisuals
            assertEquals(TransientNoticeKind.Information, visuals?.kind)
        }
        assertTrue(hint.bottom <= actions.top)
        assertEquals(bounds, forward.getUnclippedBoundsInRoot())
        composeRule.onRoot().captureRoboImage("src/test/snapshots/media_viewer_forward_download_${name}_hint.png")
    }
}
