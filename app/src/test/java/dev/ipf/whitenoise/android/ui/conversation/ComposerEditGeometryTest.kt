package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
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

    /** The keyboard can reach the dock while a tall bubble still needs its original line count. */
    @Test
    fun earlyDockClearsTheKeyboardWithoutCuttingOffTheLastSourceLine() {
        val bubble = Rect(36f, 330f, 340f, 530f)
        val pill = Rect(8f, 270f, 352f, 410f)
        val editor = Rect(20f, 288f, 340f, 370f)
        for (extent in listOf(288f, 310f, editor.width)) {
            val start = editReflowStart(288f, editor.width, extent, shrinking = true)
            var previousHeight = bubble.height
            for (frame in 0..100) {
                val p = frame / 100f
                val vertical = editVerticalProgress(bubble, pill, pill, p)
                val height = editHeightProgress(bubble, pill, p, vertical, start)
                val bounds = editFlightBounds(bubble, pill, p, vertical, height)
                val clip = editTextViewport(bounds, pill, editor, p, false, start)
                assertEquals(pill.bottom, bounds.bottom, 0f)
                assertTrue(previousHeight - bounds.height in 0f..1.34f)
                previousHeight = bounds.height
                if (!useEditorWrapping(false, p, start)) {
                    assertEquals(bubble.height, bounds.height, 0f)
                    assertTrue(clip.top <= bounds.top + 10f)
                    assertTrue(clip.bottom >= bounds.top + 190f)
                } else {
                    assertLineFits(clip, p, extent)
                }
                if (frame == 100) {
                    assertEquals(pill, bounds)
                    assertEquals(editor, clip)
                }
            }
        }
        assertEquals(0.7f, editHeightProgress(bubble, pill, 0.1f, 0.7f, null), 0f)
        assertEquals(0.7f, editHeightProgress(pill, bubble, 0.1f, 0.7f, 0.55f), 0f)
    }

    /** Check the visible space on either side of the text anchor as the shell grows wider. */
    private fun assertLineFits(
        clip: Rect,
        p: Float,
        extent: Float,
    ) {
        for (rtl in listOf(false, true)) {
            val anchor = if (rtl) clip.right - 16f * (1f - p) else clip.left + 16f * (1f - p)
            val space = if (rtl) anchor - clip.left else clip.right - anchor
            val scale = editLineScale(space, extent)
            assertTrue(scale * extent <= space + 0.001f)
            if (p == 1f) assertEquals(1f, scale, 0f)
        }
    }

    /** Replay a near-width line in both directions. The original 55% switch clipped 18 pixels. */
    @Test
    fun editorLineFitsAtEveryFrameAfterRewrap() {
        verifyLineFit(rtl = false)
        verifyLineFit(rtl = true)
    }

    /** Follow each frame through ordinary, near-width and edge-to-edge editor lines. */
    private fun verifyLineFit(rtl: Boolean) {
        val pill = Rect(42f, 900f, 1038f, 1200f)
        val editor = Rect(79f, 937f, 1001f, 1080f)
        val bubble = if (rtl) Rect(44f, 600f, 932f, 760f) else Rect(148f, 600f, 1036f, 760f)
        val text = bubble.deflate(32f)
        for (extent in listOf(850f, 910f, 922f)) {
            val start = editReflowStart(856f, editor.width, extent)
            assertTrue(start >= EDIT_TEXT_REFLOW_PROGRESS)
            if (extent == 910f) assertEquals(54f / 66f, start, 0.001f)
            for (frame in 0..100) {
                val p = frame / 100f
                val bounds = editFlightBounds(bubble, pill, p, p)
                val clip = editTextViewport(bounds, pill, editor, p, false, start)
                val anchor = editTextAnchorX(bubble, text, pill, editor, bounds, rtl, p)
                if (useEditorWrapping(false, p, start)) {
                    val space = if (rtl) anchor - clip.left else clip.right - anchor
                    assertTrue(space >= extent - 0.001f)
                } else {
                    assertEquals(bounds.bottom, clip.bottom, 0f)
                }
                if (frame == 100) assertEquals(editor, clip)
            }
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

    /** Keep timeline text out of the moving bubble even when a frame skips across the handoff. */
    @Test
    fun editorCoversTheTimelineBeforeTheBubbleFades() {
        for (frame in 0..100) {
            val progress = frame / 100f
            val uncovered = (1f - editShellAlpha(progress)) * (1f - editComposerSurfaceAlpha(progress))
            assertEquals(0f, uncovered, 0f)
        }
    }

    /** No frame may draw real editor controls while the whole conversation is blurred. */
    @Test
    fun backdropClearsBeforeTheComposerAppears() {
        for (frame in 0..100) {
            val progress = frame / 100f
            val blur = editBackdropPresence(progress)
            assertEquals(0f, blur * editComposerSurfaceAlpha(progress), 0f)
        }
    }

    /** Cold wake defers ambiguous projection, moves unambiguous edges, clamps IME, and records on draw. */
    @Test
    fun editWakeOffsetClampsAboveRisingImeAndTopOfCanvasAndOnlyRecordsOnDraw() {
        val state =
            EditFlightImeState(imeCoupled = true, wakeTravelPx = 32f).apply {
                landingStartProgress = null
                canvasCoordinates = FakeCanvasCoordinates(Offset.Zero, IntSize(400, 800))
            }
        val resting = Rect(16f, 700f, 384f, 776f)
        val cold = EditImeMetrics(imeBottomPx = 0, imeTargetBottomPx = 0, navBottomPx = 24, heldImeBottomPx = null)
        // Any in-canvas bubble above resting.top defers downward wake while a tall projected dock could land above it.
        val upperInCanvas = Rect(120f, 240f, 340f, 310f)
        assertEquals(0f, state.editWakeOffsetPx(upperInCanvas, resting, EDIT_COLD_LEAD_END, cold), 0f)
        // Without IME projection (e.g. tabletop posture), downward direction toward restingSurface is unambiguous.
        val nonProjected = cold.copy(usesImeProjection = false)
        assertEquals(32f, state.editWakeOffsetPx(upperInCanvas, resting, EDIT_COLD_LEAD_END, nonProjected), 0.01f)
        // A bubble starting strictly above canvas.top glides downward without jumping or overshooting canvas.top.
        val aboveCanvas = Rect(120f, -20f, 340f, 40f)
        assertEquals(20f, state.editWakeOffsetPx(aboveCanvas, resting, EDIT_COLD_LEAD_END, cold), 0.01f)
        // Bubble strictly below the resting editor glides upward without overshooting resting.top.
        val belowResting = Rect(120f, 712f, 340f, 792f)
        assertEquals(-12f, state.editWakeOffsetPx(belowResting, resting, EDIT_COLD_LEAD_END, cold), 0.01f)
        // Ambiguous lower-half bubble defers vertical wake motion while cold.
        val lowFrame = Rect(120f, 520f, 340f, 600f)
        assertEquals(0f, state.editWakeOffsetPx(lowFrame, resting, EDIT_COLD_LEAD_END, cold), 0f)
        // Non-draw reads with a rising IME clamp above the keyboard edge without mutating lastWakeOffsetPx.
        val risingIme = cold.copy(imeBottomPx = 240)
        assertEquals(-40f, state.editWakeOffsetPx(lowFrame, resting, EDIT_COLD_LEAD_END, risingIme), 0.01f)
        assertEquals(0f, state.lastWakeOffsetPx, 0f)
        // Draw reads record lastWakeOffsetPx and clamp strictly above the rising IME edge (800 - 240 = 560).
        val drawn = state.editWakeOffsetPx(lowFrame, resting, EDIT_COLD_LEAD_END, risingIme, recordDraw = true)
        assertEquals(-40f, drawn, 0.01f)
        assertEquals(-40f, state.lastWakeOffsetPx, 0.01f)
        // A tall rising IME must never push the bubble top above canvas.top (0f).
        val topFrame = Rect(120f, 20f, 340f, 100f)
        val topClamped = state.editWakeOffsetPx(topFrame, resting, EDIT_COLD_LEAD_END, cold.copy(imeBottomPx = 760))
        assertEquals(-20f, topClamped, 0.01f)
        assertEquals(0f, topFrame.top + topClamped, 0.01f)
        // Latching freezes the last drawn offset once landing starts.
        state.latchWakeOffset()
        state.landingStartProgress = EDIT_COLD_LEAD_END
        assertEquals(-40f, state.editWakeOffsetPx(lowFrame, resting, 0.8f, risingIme, recordDraw = true), 0.01f)
    }

    /** A bubble taller than the canvas skips wake offset instead of crashing coerceIn. */
    @Test
    fun editWakeOffsetHandlesOversizedBubbleWithoutCrashing() {
        val state =
            EditFlightImeState(imeCoupled = true, wakeTravelPx = 32f).apply {
                landingStartProgress = null
                canvasCoordinates = FakeCanvasCoordinates(Offset.Zero, IntSize(400, 800))
            }
        val resting = Rect(16f, 700f, 384f, 776f)
        val oversized = Rect(20f, -40f, 380f, 860f)
        val cold = EditImeMetrics(imeBottomPx = 0, imeTargetBottomPx = 0, navBottomPx = 24, heldImeBottomPx = null)
        assertEquals(0f, state.editWakeOffsetPx(oversized, resting, EDIT_COLD_LEAD_END, cold, recordDraw = true), 0f)
        assertEquals(0f, state.lastWakeOffsetPx, 0f)
    }

    /** Vertical progress stays zero while waiting for a destination even if the IME inset begins rising. */
    @Test
    fun verticalProgressStaysZeroBeforeLandingStartsEvenWithRisingIme() {
        val state = EditFlightImeState(imeCoupled = true).apply { landingStartProgress = null }
        val source = Rect(120f, 520f, 340f, 600f)
        val target = Rect(16f, 440f, 384f, 560f)
        val live = Rect(16f, 500f, 384f, 620f)
        val rising = EditImeMetrics(imeBottomPx = 240, imeTargetBottomPx = 0, navBottomPx = 24, heldImeBottomPx = null)
        assertEquals(0f, state.verticalProgress(source, target, live, 0.25f, rising), 0f)
    }
}

/** Minimal attached [LayoutCoordinates] stub for pure-JUnit wake-offset geometry tests. */
private class FakeCanvasCoordinates(
    private val origin: Offset,
    override val size: IntSize,
) : LayoutCoordinates {
    override val providedAlignmentLines: Set<AlignmentLine> = emptySet()
    override val parentLayoutCoordinates: LayoutCoordinates? = null
    override val parentCoordinates: LayoutCoordinates? = null
    override val isAttached: Boolean = true

    /** Translates a window coordinate into this canvas's local coordinate space. */
    override fun windowToLocal(relativeToWindow: Offset): Offset = relativeToWindow - origin

    /** Translates a local coordinate into window coordinates. */
    override fun localToWindow(relativeToLocal: Offset): Offset = origin + relativeToLocal

    /** Translates a local coordinate into root coordinates. */
    override fun localToRoot(relativeToLocal: Offset): Offset = origin + relativeToLocal

    /** Translates a local coordinate into screen coordinates. */
    override fun localToScreen(relativeToLocal: Offset): Offset = origin + relativeToLocal

    /** Returns [relativeToSource] directly for single-root test geometry. */
    override fun localPositionOf(
        sourceCoordinates: LayoutCoordinates,
        relativeToSource: Offset,
    ): Offset = relativeToSource

    /** Returns the full canvas bounds for single-root test geometry. */
    override fun localBoundingBoxOf(
        sourceCoordinates: LayoutCoordinates,
        clipBounds: Boolean,
    ): Rect = Rect(Offset.Zero, size.toSize())

    /** Reports no custom alignment lines for the fake canvas. */
    override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified
}
