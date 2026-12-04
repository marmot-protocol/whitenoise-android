package dev.ipf.whitenoise.android.ui.common

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The edge fade's layer decides its compositing strategy from the scroll edges. A layer block that recomputes a
 * derived state lets other layers' updates run nested inside it and take over its properties, so that decision
 * has to come from plain state.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ScrollEdgeFadeLayerTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Width of the scrolling column, narrowed by the test to lay its content out again. */
    private var hostWidth by mutableStateOf(WIDE_HOST_WIDTH)

    /**
     * A link owns a clip layer shaped like its own text. Narrowing the column lays that text out again in the
     * same pass that changes the column's scroll range and reruns the fade's layer block, and the column must
     * not come out wearing the link's clip: the row below the link still paints its text.
     */
    @Test
    fun relaidOutLinkDoesNotClipTheFadingColumn() {
        composeRule.mainClock.autoAdvance = false
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            WhiteNoiseTheme {
                Column(Modifier.width(hostWidth).height(VIEWPORT_HEIGHT).fadingVerticalScroll()) {
                    Text(wrappedLink())
                    repeat(ROWS) { row -> Text("Row $row") }
                }
            }
        }
        repeat(SETTLED_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            drawRoot(view)
        }

        hostWidth = NARROW_HOST_WIDTH
        repeat(SETTLED_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            drawRoot(view)
        }

        val pixels = drawRoot(view)
        val below = "Row 0"
        val bounds =
            composeRule
                .onAllNodesWithText(below, useUnmergedTree = true)
                .fetchSemanticsNodes()
                .single()
                .boundsInRoot
        assertTrue("The row under the link left the viewport: $bounds", bounds.bottom <= pixels.height)
        assertTrue("\"$below\" is laid out at $bounds but its text never painted", distinctColors(pixels, bounds) > 1)
    }

    /** One link too long for a line at either width, followed by plain words. */
    private fun wrappedLink() =
        buildAnnotatedString {
            val url = "https://example.com/" + "a-long-path-segment/".repeat(LINK_SEGMENTS)
            withLink(LinkAnnotation.Url(url)) { append(url) }
            append(" and a few more words")
        }

    /** Counts the colors inside [bounds], more than one once text has painted there. */
    private fun distinctColors(
        pixels: Bitmap,
        bounds: Rect,
    ): Int {
        val colors = mutableSetOf<Int>()
        for (y in bounds.top.toInt() until bounds.bottom.toInt()) {
            for (x in bounds.left.toInt() until bounds.right.toInt()) colors += pixels.getPixel(x, y)
        }
        return colors.size
    }

    /** Draws the root once, as one frame's traversal does, and returns the pixels. */
    private fun drawRoot(view: View): Bitmap {
        lateinit var bitmap: Bitmap
        composeRule.runOnUiThread {
            assertTrue("The root has no size to draw", view.width > 0 && view.height > 0)
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
        }
        return bitmap
    }

    private companion object {
        const val SETTLED_FRAMES = 3
        const val LINK_SEGMENTS = 4

        /** Enough rows to overflow the viewport at both widths, so narrowing changes the scroll range. */
        const val ROWS = 30
        val VIEWPORT_HEIGHT = 300.dp
        val WIDE_HOST_WIDTH = 360.dp
        val NARROW_HOST_WIDTH = 200.dp
    }
}
