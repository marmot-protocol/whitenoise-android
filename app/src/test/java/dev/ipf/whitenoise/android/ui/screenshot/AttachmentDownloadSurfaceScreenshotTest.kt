package dev.ipf.whitenoise.android.ui.screenshot

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPendingFrame
import dev.ipf.whitenoise.android.ui.conversation.media.TileTransfer
import dev.ipf.whitenoise.android.ui.conversation.media.VideoViewerUnavailable
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for determinate attachment download progress in full-screen photo and video viewers. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AttachmentDownloadSurfaceScreenshotTest : ShotsComposeTest() {
    /** Full-screen video viewer displays determinate byte progress and cancel affordance in light theme. */
    @Test
    fun videoViewerDeterminateProgressLight() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                VideoViewerUnavailable(
                    cacheInvalidating = false,
                    playbackInvalidated = false,
                    loadFailed = false,
                    onPlaybackRetry = {},
                    onLoadRetry = {},
                    transfer = activeTransfer(),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/video_viewer_determinate_progress_light.png")
    }

    /** Full-screen video viewer determinate progress in AMOLED dark theme, RTL layout, and 2x font scale. */
    @Test
    fun videoViewerDeterminateProgressAmoledLargeRtl() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                VideoViewerUnavailable(
                    cacheInvalidating = false,
                    playbackInvalidated = false,
                    loadFailed = false,
                    onPlaybackRetry = {},
                    onLoadRetry = {},
                    transfer = activeTransfer(),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            "src/test/snapshots/video_viewer_determinate_progress_amoled_large_rtl.png",
        )
    }

    /** Full-screen image viewer shows determinate progress over a blurred/preview underlay in dark theme. */
    @Test
    fun mediaViewerPendingDeterminateProgressDark() {
        val underlay =
            Bitmap
                .createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.rgb(39, 71, 111)) }
                .asImageBitmap()
        composeRule.setContent {
            ShotsTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    MediaViewerPendingFrame(
                        cachedThumbnail = underlay,
                        thumbhashImage = null,
                        displayName = "photo.jpg",
                        failed = false,
                        onRetry = {},
                        transfer = activeTransfer(),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            "src/test/snapshots/media_viewer_pending_determinate_progress_dark.png",
        )
    }

    private fun activeTransfer(): TileTransfer =
        TileTransfer(
            state = AttachmentTransferState.Downloading,
            progress =
                NativeAttachmentProgress(
                    phase = AttachmentTransferStateFfi.DOWNLOADING,
                    attempt = 1u,
                    received = 5_000_000uL,
                    total = 10_000_000uL,
                    retryAt = null,
                    reference = "body",
                ),
            cancellation = AttachmentCancellationState.None,
            suppressed = false,
            onCancel = {},
        )
}
