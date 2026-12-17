package dev.ipf.whitenoise.android.ui.conversation.media

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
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
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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

    /** A download the reader cancelled, outside the viewer's own load, offers Download again instead of a spinner. */
    @Test
    fun userCancelledDownloadOffersRetryInsteadOfSpinner() {
        var retries = 0
        val cancelled =
            TileTransfer(
                state = AttachmentTransferState.Cancelled,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                onCancel = {},
            )
        composeRule.setThemed {
            VideoViewerUnavailable(
                cacheInvalidating = false,
                playbackInvalidated = false,
                loadFailed = false,
                onPlaybackRetry = {},
                onLoadRetry = { retries++ },
                transfer = cancelled,
            )
        }
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(0)
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule
            .onNodeWithContentDescription(app.getString(R.string.media_download_cancelled), substring = true)
            .performClick()
        assertEquals(1, retries)
    }

    /** Cancelling a playback-failure redownload clears cacheInvalidating so Retry reappears without leaving. */
    @Test
    fun cancellingPlaybackRecoveryReturnsViewerToRetryState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val (fixture, controller) = openRecoveryFixture()
        val reference = attachmentReference("clip.mp4", "video/mp4", "a".repeat(64), "b".repeat(64), "c".repeat(24))
        val gate = CompletableDeferred<Unit>()
        var cacheInvalidating by mutableStateOf(false)
        var playbackInvalidated by mutableStateOf(true)
        var recoveryCalls = 0
        val jobState = mutableStateOf<Job?>(null)
        try {
            composeRule.setThemed {
                val scope = rememberCoroutineScope()
                VideoViewerUnavailable(
                    cacheInvalidating = cacheInvalidating,
                    playbackInvalidated = playbackInvalidated,
                    loadFailed = false,
                    onPlaybackRetry = {
                        retryVideoPlaybackInViewer(
                            controller = controller,
                            scope = scope,
                            playbackRecoveryJob = jobState,
                            context = context,
                            messageIdHex = MediaDownloadIntegrationFixture.request(0).messageIdHex,
                            attachmentIndex = 0,
                            reference = reference,
                            mine = false,
                            onStateChange = { invalidating, invalidated, _ ->
                                cacheInvalidating = invalidating
                                playbackInvalidated = invalidated
                            },
                            recover = {
                                recoveryCalls++
                                gate.await()
                                throw CancellationException("user cancelled redownload")
                            },
                        )
                    },
                    onLoadRetry = {},
                )
            }
            composeRule.onNodeWithContentDescription(retryLabel).performClick()
            awaitMainCondition { recoveryCalls == 1 && cacheInvalidating }
            gate.complete(Unit)
            awaitMainCondition { !cacheInvalidating }
            assertFalse(cacheInvalidating)
            assertTrue(playbackInvalidated)
            composeRule.onNodeWithContentDescription(retryLabel).assertIsDisplayed()
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    private fun openRecoveryFixture(): Pair<MediaDownloadIntegrationFixture, ConversationController> {
        val fixture = MediaDownloadIntegrationFixture()
        val controller = fixture.groupController()
        return fixture to controller
    }

    private fun awaitMainCondition(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            condition()
        }
    }

    private fun tapCorner(insetDp: Float) {
        val inset = cornerInset(insetDp)
        composeRule.onNodeWithContentDescription(retryLabel).performTouchInput { click(Offset(inset, inset)) }
        composeRule.waitForIdle()
    }

    private fun cornerInset(insetDp: Float): Float = with(composeRule.density) { insetDp.dp.toPx() }
}
