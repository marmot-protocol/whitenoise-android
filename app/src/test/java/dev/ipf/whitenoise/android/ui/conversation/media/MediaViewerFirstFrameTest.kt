package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Verifies a cached viewer thumbnail is a useful first frame, not a synthetic download spinner. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class MediaViewerFirstFrameTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun cachedThumbnailRendersWithoutLoadingIndicator() {
        val thumbnail = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).asImageBitmap()
        composeRule.setContent {
            Box(Modifier.fillMaxSize()) {
                MediaViewerPendingFrame(thumbnail, null, "cached.jpg", failed = false, onRetry = {})
            }
        }

        composeRule.onNodeWithContentDescription("cached.jpg").assertExists()
        composeRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            .assertCountEquals(0)
    }

    @Test
    fun activeViewerDownloadOverlaysDeterminateProgressAndCancelControl() {
        val thumbnail = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).asImageBitmap()
        var cancelled = 0
        val active =
            TileTransfer(
                state = AttachmentTransferState.Downloading,
                progress =
                    NativeAttachmentProgress(
                        AttachmentTransferStateFfi.DOWNLOADING,
                        1u,
                        4_000_000uL,
                        8_000_000uL,
                        null,
                        "body",
                    ),
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                onCancel = { cancelled++ },
            )
        composeRule.setContent {
            Box(Modifier.fillMaxSize()) {
                MediaViewerPendingFrame(thumbnail, null, "remote.jpg", failed = false, onRetry = {}, transfer = active)
            }
        }

        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(1)
        composeRule.onNodeWithContentDescription("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").performClick()
        assertEquals(1, cancelled)
    }
}
