package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerEditGeometryTest {
    /** Replay the two-line bubble that becomes one line above the edit toolbar. */
    @Test
    fun lastLineRemainsVisibleUntilTheEditorRewrapsIt() {
        val bubble = Rect(36f, 20f, 340f, 76f)
        val pill = Rect(8f, 100f, 352f, 200f)
        val editor = Rect(20f, 110f, 340f, 142f)
        var previousInset = 0f
        for (frame in 0..100) {
            val p = frame / 100f
            val bounds = editFlightBounds(bubble, pill, p, p)
            val clip = editTextViewport(bounds, pill, editor, p, sameWrap = false)
            val inset = bounds.bottom - clip.bottom
            if (!useEditorWrapping(false, p)) assertEquals(bounds.bottom, clip.bottom, 0f)
            assertTrue(inset >= previousInset)
            previousInset = inset
            if (frame == 100) assertEquals(editor, clip)
        }
    }

    /** The sibling Send button must stay at the same relative point on either side of the pill. */
    @Test
    fun trailingActionFollowsThePillPivotInBothDirections() {
        val pill = Rect(20f, 200f, 340f, 320f)
        val transform = ComposerEditSurfaceTransform(0.75f, 10f, -55f, 0.9f, 1.1f)
        for (left in listOf(24f, 288f)) {
            val action = Rect(left, 270f, left + 48f, 318f)
            val moved = transform.aroundPill(pill, action)
            val delta = action.center - pill.center
            assertEquals(0.75f, moved.alpha, 0f)
            assertEquals(190f + delta.x * 0.9f, action.center.x + moved.translationX, 0.001f)
            assertEquals(205f + delta.y * 1.1f, action.center.y + moved.translationY, 0.001f)
        }
    }

    /** No frame may draw real editor controls while the whole conversation is blurred. */
    @Test
    fun backdropClearsBeforeTheComposerAppears() {
        val flight = EditFlightImeState(imeCoupled = true)
        for (frame in 0..100) {
            val progress = frame / 100f
            val blur = editBackdropPresence(progress)
            assertEquals(0f, blur * flight.composerSurfaceAlpha(progress), 0f)
        }
    }
}
