package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.ui.conversation.editFlightBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The popup and activity can submit different frames while a message moves into the editor. */
class FocusedMessageEditChromeTest {
    /** A two-line message grew through the menu stroke while the popup repeated its previous frame. */
    @Test
    fun previousPanelFrameClearsTheGrowingBubble() {
        val preview = Rect(148f, 1210f, 1036f, 1377f)
        val target = Rect(42f, 1262f, 1038f, 1483f)
        val panelTop = 1399f
        val nextBubbleBottom = 1427f
        val progress = 0.15f
        val alpha = editChromeAlpha(1f, handedOff = true, handoffProgress = progress)
        val flight = editFlightBounds(preview, target, progress, editChromeVerticalProgress(alpha))
        val parting = (1f - alpha) * 26f
        val panel = preview.editChromeEdgeOffset(flight, true, false, LayoutDirection.Ltr, parting)
        val rail = preview.editChromeEdgeOffset(flight, true, true, LayoutDirection.Ltr, parting)

        assertTrue("The menu is still visible", alpha in 0.6f..0.8f)
        assertTrue("Parting alone would draw across the message", panelTop + parting < nextBubbleBottom)
        assertTrue(panelTop + panel.y - nextBubbleBottom >= panelTop - preview.bottom)
        assertEquals(-parting, rail.y, 0.001f)
    }

    /** A long flight can move several control heights between two early draws in either direction. */
    @Test
    fun leadingEdgeProtectsTheNextFrameOnLongFlights() {
        val preview = Rect(320f, 1110f, 1020f, 1260f)
        val progress = 0.047f
        val nextProgress = 0.182f
        val alpha = editChromeAlpha(1f, handedOff = true, handoffProgress = progress)
        for (dy in listOf(-1000f, 1000f)) {
            val target = preview.translate(0f, dy)
            val flight = editFlightBounds(preview, target, progress, editChromeVerticalProgress(alpha))
            val next = editFlightBounds(preview, target, nextProgress, nextProgress)
            val rail = preview.editChromeEdgeOffset(flight, true, true, LayoutDirection.Ltr, 2f)
            val panel = preview.editChromeEdgeOffset(flight, true, false, LayoutDirection.Ltr, 2f)

            assertTrue(preview.top + rail.y <= minOf(preview.top, next.top))
            assertTrue(preview.bottom + panel.y >= maxOf(preview.bottom, next.bottom))
        }
    }

    /** Opposite vertical edges move independently and the bubble's physical anchor mirrors in RTL. */
    @Test
    fun growingEditorClearsBothControlsAndMirrorsTheHorizontalAnchor() {
        val preview = Rect(40f, 100f, 130f, 150f)
        val flight = Rect(18f, 30f, 234f, 330f)
        val ltr = LayoutDirection.Ltr
        val rtl = LayoutDirection.Rtl
        assertEquals(Offset(104f, -78f), preview.editChromeEdgeOffset(flight, true, true, ltr, 8f))
        assertEquals(Offset(104f, 188f), preview.editChromeEdgeOffset(flight, true, false, ltr, 8f))
        assertEquals(Offset(-22f, -78f), preview.editChromeEdgeOffset(flight, true, true, rtl, 8f))
        assertEquals(Offset(-22f, 188f), preview.editChromeEdgeOffset(flight, true, false, rtl, 8f))
        assertEquals(Offset(-22f, 188f), preview.editChromeEdgeOffset(flight, false, false, ltr, 8f))
        assertEquals(Offset(104f, -78f), preview.editChromeEdgeOffset(flight, false, true, rtl, 8f))
    }

    /** Before the first displacement the popup retains its pose. The controls clear on the existing fade. */
    @Test
    fun handoffStartsAtRestAndFinishesWithTheMenuFade() {
        val preview = Rect(64f, 40f, 344f, 88f)
        assertEquals(0f, editChromeVerticalProgress(1f), 0f)
        for (above in listOf(true, false)) {
            assertEquals(Offset.Zero, preview.editChromeEdgeOffset(preview, true, above, LayoutDirection.Ltr, 0f))
        }
        val alpha = editChromeAlpha(1f, handedOff = true, handoffProgress = EDIT_CHROME_EXIT_END)
        assertEquals(0f, alpha, 0f)
        assertEquals(1f, editChromeVerticalProgress(alpha), 0f)
    }
}
