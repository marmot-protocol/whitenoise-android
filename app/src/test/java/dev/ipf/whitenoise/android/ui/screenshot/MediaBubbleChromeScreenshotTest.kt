package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.media.PendingFilePill
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceWaveform
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pixel baseline for media-bubble chrome that renders without a live
 * conversation controller: the pending file pill and the voice waveform.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class MediaBubbleChromeScreenshotTest : ShotsComposeTest() {
    @Test fun mediaBubbleChromeLight() {
        render(darkTheme = false)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/media_bubble_chrome_light.png")
    }

    @Test fun mediaBubbleChromeDark() {
        render(darkTheme = true)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/media_bubble_chrome_dark.png")
    }

    /** Dark chrome at font scale 1.6 in RTL with a long file name and a translated status. */
    @Test fun mediaBubbleChromeLargeRtl() {
        render(
            darkTheme = true,
            fontScale = 1.6f,
            layoutDirection = LayoutDirection.Rtl,
            fileName = "quarterly-roadmap-with-a-very-long-filename.pdf",
            statusLabel = "Wird hochgeladen …",
        )
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/media_bubble_chrome_dark_large_rtl.png")
    }

    private fun render(
        darkTheme: Boolean,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fileName: String = "trip-notes.pdf",
        statusLabel: String = "Uploading",
    ) {
        val bars = FloatArray(24) { i -> 0.2f + 0.8f * ((i * 7) % 10) / 10f }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(density = 1f, fontScale = fontScale),
                LocalLayoutDirection provides layoutDirection,
            ) {
                WhiteNoiseTheme(darkTheme = darkTheme) {
                    Surface {
                        Column(modifier = Modifier.width(360.dp).padding(8.dp).testTag(TAG)) {
                            PendingFilePill(
                                fileName = fileName,
                                mediaType = "application/pdf",
                                sizeBytes = 48_213L,
                                failed = false,
                                statusLabel = statusLabel,
                            )
                            PendingFilePill(
                                fileName = "trail-map.gpx",
                                mediaType = "application/gpx+xml",
                                sizeBytes = 9_004L,
                                failed = true,
                                statusLabel = "Failed",
                                onRetry = {},
                            )
                            VoiceWaveform(
                                bars = bars,
                                progress = 0.4f,
                                playedColor = MaterialTheme.colorScheme.primary,
                                remainingColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(240.dp).height(32.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "media-bubble-chrome"
    }
}
