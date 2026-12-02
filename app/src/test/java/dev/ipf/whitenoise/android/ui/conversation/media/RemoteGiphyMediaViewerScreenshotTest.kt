package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A tapped GIPHY card opens in the shared zoomable viewer, with its credit as the title. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class RemoteGiphyMediaViewerScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun giphyViewerLight() {
        render(darkTheme = false, presentation = DecodedAttachmentPresentation.Static(sampleBitmap()))
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_viewer_light.png")
    }

    @Test
    fun giphyViewerDark() {
        render(darkTheme = true, presentation = DecodedAttachmentPresentation.Static(sampleBitmap()))
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_viewer_dark.png")
    }

    /** A failed viewer decode offers the shared retry instead of a blank screen. */
    @Test
    fun giphyViewerFailedRetries() {
        var retries = 0
        render(darkTheme = false, presentation = null, failed = true, onRetry = { retries++ })
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_viewer_failed.png")
        composeRule.onNodeWithText("Tap to retry").performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    /** Double-tap and the accessibility action both zoom the GIF, so small GIFs can be inspected. */
    @Test
    fun giphyViewerZooms() {
        val state = render(darkTheme = false, presentation = DecodedAttachmentPresentation.Static(sampleBitmap()))
        composeRule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).performTouchInput { doubleClick(center) }
        composeRule.runOnIdle { assertTrue("double-tap zooms in: ${state.scale}", state.scale > 1f) }
        composeRule.runOnIdle {
            state.scale = 1f
            state.offset = Offset.Zero
        }
        val zoomIn =
            composeRule
                .onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .first { it.label == "Zoom in" }
        composeRule.runOnIdle { assertTrue(zoomIn.action()) }
        composeRule.runOnIdle { assertTrue("zoom action zooms in: ${state.scale}", state.scale > 1f) }
    }

    private class ViewerState {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
    }

    private fun render(
        darkTheme: Boolean,
        presentation: DecodedAttachmentPresentation?,
        failed: Boolean = false,
        onRetry: () -> Unit = {},
    ): ViewerState {
        val state = ViewerState()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme) {
                var chromeVisible by remember { mutableStateOf(true) }
                MediaViewerFrame(
                    senderLabel = "via GIPHY · Marmot Studio",
                    recordedAtLabel = "",
                    onDismiss = {},
                    snackbarHostState = remember { SnackbarHostState() },
                    chromeVisible = chromeVisible,
                ) {
                    RemoteGiphyViewerBody(
                        presentation = presentation,
                        description = "GIF via GIPHY",
                        animate = true,
                        loading = presentation == null && !failed,
                        failed = failed,
                        animationFailed = false,
                        scale = state.scale,
                        offset = state.offset,
                        onScaleChange = { state.scale = it },
                        onOffsetChange = { state.offset = it },
                        onChromeToggle = { chromeVisible = !chromeVisible },
                        onRetry = onRetry,
                    )
                }
            }
        }
        return state
    }

    private fun sampleBitmap(): Bitmap =
        Bitmap.createBitmap(256, 188, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(35, 18, 70))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(95, 225, 180) }
            canvas.drawCircle(70f, 94f, 48f, paint)
            paint.color = Color.rgb(255, 190, 70)
            canvas.drawCircle(150f, 82f, 58f, paint)
            paint.color = Color.rgb(245, 90, 135)
            canvas.drawCircle(214f, 118f, 44f, paint)
        }
}
