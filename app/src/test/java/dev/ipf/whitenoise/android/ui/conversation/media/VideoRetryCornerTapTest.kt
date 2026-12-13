package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A round press highlight must not trim the tap area: a tap in a retry control's corner, inside its square box but
 * outside the drawn circle, still retries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class VideoRetryCornerTapTest {
    @get:Rule val composeRule = createComposeRule()

    private val retryLabel =
        ApplicationProvider.getApplicationContext<android.content.Context>().getString(R.string.video_failed)

    @Test
    fun viewerRetryTakesACornerTap() {
        var retries = 0
        composeRule.setThemed {
            VideoViewerUnavailable(
                cacheInvalidating = false,
                playbackInvalidated = true,
                loadFailed = false,
                onPlaybackRetry = { retries++ },
                onLoadRetry = {},
            )
        }
        tapCorner(insetDp = 4f)
        assertEquals(1, retries)
    }

    @Test
    fun videoViewerShowsDeterminateProgressAndCancelsOnTap() {
        var cancelled = 0
        val active =
            TileTransfer(
                state = AttachmentTransferState.Downloading,
                progress =
                    NativeAttachmentProgress(
                        AttachmentTransferStateFfi.DOWNLOADING,
                        1u,
                        5_000_000uL,
                        10_000_000uL,
                        null,
                        "body",
                    ),
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                onCancel = { cancelled++ },
            )
        composeRule.setThemed {
            VideoViewerUnavailable(
                cacheInvalidating = false,
                playbackInvalidated = false,
                loadFailed = false,
                onPlaybackRetry = {},
                onLoadRetry = {},
                transfer = active,
            )
        }
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(1)
        composeRule.onNodeWithContentDescription("5.0", substring = true).performClick()
        assertEquals(1, cancelled)
    }

    private fun tapCorner(insetDp: Float) {
        val inset = cornerInset(insetDp)
        composeRule.onNodeWithContentDescription(retryLabel).performTouchInput { click(Offset(inset, inset)) }
        composeRule.waitForIdle()
    }

    private fun cornerInset(insetDp: Float): Float = with(composeRule.density) { insetDp.dp.toPx() }
}
