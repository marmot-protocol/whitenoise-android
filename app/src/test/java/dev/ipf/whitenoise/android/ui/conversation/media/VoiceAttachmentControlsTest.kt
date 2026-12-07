package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class VoiceAttachmentControlsTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The speed pill names the current multiplier and advances it on tap while the clip is active. */
    @Test
    fun speedPillCyclesSpeedWhileClipIsActive() {
        var cycles = 0
        render(isPlaying = true, playbackSpeed = 1.5f, onCycleSpeed = { cycles++ })

        composeRule.onNodeWithContentDescription("Playback speed 1.5×").assertIsDisplayed().performClick()

        assertEquals(1, cycles)
    }

    /** A clip that is neither playing nor paused shows no speed action at all. */
    @Test
    fun speedPillIsHiddenWithoutActivePlayback() {
        render(isPlaying = false, playbackSpeed = null)

        composeRule.onAllNodesWithContentDescription("Playback speed", substring = true).assertCountEquals(0)
    }

    /** Tapping the track seeks to the tapped fraction of the clip. */
    @Test
    fun trackTapSeeksToTheTappedFraction() {
        val fractions = mutableListOf<Float>()
        render(isPlaying = true, playbackSpeed = 1f, onSeek = { fractions += it })

        composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG).performTouchInput {
            down(Offset(width * 0.75f, centerY))
            up()
        }

        assertTrue("expected a seek near 0.75, got $fractions", fractions.isNotEmpty())
        assertEquals(0.75f, fractions.last(), 0.05f)
    }

    /** A horizontal drag scrubs continuously and finishes at the release fraction. */
    @Test
    fun trackDragScrubsToTheReleasePoint() {
        val fractions = mutableListOf<Float>()
        render(isPlaying = true, playbackSpeed = 1f, onSeek = { fractions += it })

        composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG).performTouchInput {
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.5f, centerY))
            moveTo(Offset(width * 0.9f, centerY))
            up()
        }

        assertTrue("expected several scrub samples, got $fractions", fractions.size >= 3)
        assertTrue(fractions.zipWithNext().all { (previous, next) -> next >= previous })
        assertEquals(0.9f, fractions.last(), 0.05f)
    }

    /** The label snaps a raw multiplier onto the three presets the runtime cycles through. */
    @Test
    fun voiceSpeedLabelSnapsToPresets() {
        assertEquals("1×", voiceSpeedLabel(1f))
        assertEquals("1×", voiceSpeedLabel(1.2f))
        assertEquals("1.5×", voiceSpeedLabel(1.5f))
        assertEquals("2×", voiceSpeedLabel(2f))
    }

    /**
     * A downloading clip keeps its real bytes on its one 48 dp Cancel target, never as visible text,
     * keeps its time label and never offers Play.
     */
    @Test
    fun aDownloadingClipOffersCancelAndKeepsItsBytesOnTheRing() {
        var cancels = 0
        renderTransfer(
            TileTransfer(
                AttachmentTransferState.Downloading,
                NativeAttachmentProgress(
                    AttachmentTransferStateFfi.DOWNLOADING,
                    1u,
                    2_000_000uL,
                    4_000_000uL,
                    null,
                    "body",
                ),
                AttachmentCancellationState.None,
                suppressed = false,
                onCancel = { cancels++ },
            ),
        )

        val bytes = "\u20682.0 MB\u2069 of \u20684.0 MB\u2069"
        composeRule.onNodeWithContentDescription(bytes).assertHasClickAction().assertWidthIsAtLeast(48.dp)
        composeRule.onAllNodesWithContentDescription("Play", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("MB", substring = true).assertCountEquals(0)
        composeRule.onNodeWithText("0:00").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(bytes).performClick()

        assertEquals(1, cancels)
    }

    /** A cancelled clip offers Download again on one tap instead of Play, without a visible transfer caption. */
    @Test
    fun aCancelledClipOffersDownloadAgain() {
        var retries = 0
        renderTransfer(
            TileTransfer(
                AttachmentTransferState.Cancelled,
                null,
                AttachmentCancellationState.None,
                suppressed = true,
                onCancel = {},
            ),
            onRetry = { retries++ },
        )

        composeRule.onAllNodesWithText("Download cancelled", substring = true).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Download cancelled", substring = true).performClick()

        assertEquals(1, retries)
    }

    /** Composes the production voice row for a clip that is not local yet, with the given transfer. */
    private fun renderTransfer(
        transfer: TileTransfer,
        onRetry: () -> Unit = {},
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                VoiceAttachmentContent(
                    loading = true,
                    failed = false,
                    startDownload = true,
                    localFileAvailable = false,
                    isPlaying = false,
                    isPaused = false,
                    activePositionMs = 0,
                    activeDurationMs = 0,
                    totalDurationMs = 0,
                    progressFraction = 0f,
                    outgoing = false,
                    onLongPress = {},
                    onActionClick = {},
                    transfer = transfer,
                    onRetryTransfer = onRetry,
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** Composes the production voice row with the given playback fixture. */
    private fun render(
        isPlaying: Boolean,
        playbackSpeed: Float?,
        onSeek: ((Float) -> Unit)? = null,
        onCycleSpeed: () -> Unit = {},
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                VoiceAttachmentContent(
                    loading = false,
                    failed = false,
                    startDownload = true,
                    localFileAvailable = true,
                    isPlaying = isPlaying,
                    isPaused = false,
                    activePositionMs = 3_000,
                    activeDurationMs = 12_000,
                    totalDurationMs = 12_000,
                    progressFraction = 0.25f,
                    outgoing = false,
                    onLongPress = {},
                    onActionClick = {},
                    playbackSpeed = playbackSpeed,
                    onSeek = onSeek,
                    onCycleSpeed = onCycleSpeed,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
