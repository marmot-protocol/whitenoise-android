package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IdentityImageCropShape
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.ui.common.IdentityImageCropDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * What the crop mask shows before an identity image is published.
 *
 * The mask is the promise the surface makes: whatever it frames is what gets uploaded. These record
 * both shapes against a source with an off-centre landmark, so a mask that drifts, stretches or
 * stops clipping is visible rather than something only the published bytes would reveal. The
 * zoom, turn and move controls are recorded on a 320 dp phone dark, right to left at twice the
 * font size, and on its side, where they sit beside the crop.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class IdentityImageCropScreenshotTest : ShotsComposeTest() {
    /** An avatar crop frames the picture in a circle. */
    @Test fun avatarCropCircleLight() = capture(IdentityImageCropShape.Circle, "identity_crop_circle_light")

    /** A group image crop frames the picture in a rounded square. */
    @Test
    fun groupCropSquareLight() = capture(IdentityImageCropShape.RoundedSquare, "identity_crop_rounded_square_light")

    /** Zoomed in on a small phone in dark theme, every zoom and move control is enabled. */
    @Test
    @Config(qualifiers = "en-w320dp-h640dp-mdpi")
    fun avatarCropZoomedDark() {
        capture(IdentityImageCropShape.Circle, "identity_crop_circle_zoomed_dark", dark = true, zoomSteps = 2)
    }

    /** Right to left at twice the font size, the zoom row mirrors while the moves keep on-screen order. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w320dp-h640dp-mdpi", fontScale = 2f)
    fun avatarCropRtlLargeFont() = capture(IdentityImageCropShape.Circle, "identity_crop_circle_rtl_large_font")

    /** On a phone on its side the controls sit beside the crop, which keeps the window's height. */
    @Test
    @Config(qualifiers = "en-w640dp-h320dp-mdpi")
    fun groupCropLandscapeLight() {
        capture(IdentityImageCropShape.RoundedSquare, "identity_crop_rounded_square_landscape_light")
    }

    /** Opens the crop over the landmark source, takes [zoomSteps] zoom-in taps and records the dialog as [name]. */
    private fun capture(
        shape: IdentityImageCropShape,
        name: String,
        dark: Boolean = false,
        zoomSteps: Int = 0,
    ) {
        val preview = landmarkSource()
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = false) {
                IdentityImageCropDialog(
                    preview = preview.asImageBitmap(),
                    sourceSize = EditorPixelSize(preview.width, preview.height),
                    shape = shape,
                    onDismiss = {},
                    onConfirm = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(ADVANCE_MILLIS)
        assertZoomAfter(0)
        repeat(zoomSteps) { tap ->
            composeRule.onNodeWithTag("identity_crop.zoom_in").performClick()
            // Idle before advancing: the tap's state write is applied on the looper, and only frames after that
            // recompose it. A tap that never reaches its zoom then fails by name rather than as a pixel diff.
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(ADVANCE_MILLIS)
            assertZoomAfter(tap + 1)
        }
        composeRule.onNodeWithTag("identity_crop.dialog").captureRoboImage("src/test/snapshots/$name.png")
    }

    /** The crop area states the zoom that [taps] zoom-in taps reach. */
    private fun assertZoomAfter(taps: Int) {
        val percent = (ZOOM_STEP.pow(taps) * PERCENT).roundToInt()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val zoom =
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                context.getString(R.string.media_viewer_image_scale, percent),
            )
        composeRule.onNodeWithTag("identity_crop.canvas").assert(zoom) { "after $taps zoom-in taps" }
    }

    private fun landmarkSource(): Bitmap {
        val bitmap = Bitmap.createBitmap(SOURCE_WIDTH, SOURCE_HEIGHT, Bitmap.Config.ARGB_8888)
        for (x in 0 until SOURCE_WIDTH) {
            for (y in 0 until SOURCE_HEIGHT) {
                val inLandmark = x < SOURCE_WIDTH / 4 && y < SOURCE_HEIGHT / 2
                bitmap.setPixel(x, y, if (inLandmark) Color.YELLOW else Color.rgb(x % 256, 90, 160))
            }
        }
        return bitmap
    }

    private companion object {
        const val SOURCE_WIDTH = 240
        const val SOURCE_HEIGHT = 120
        const val ADVANCE_MILLIS = 500L

        /** One zoom-in tap's factor, as the controls apply it. */
        const val ZOOM_STEP = 1.25f
        const val PERCENT = 100f
    }
}
