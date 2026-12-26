package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IDENTITY_IMAGE_MAX_ZOOM
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.editor.minimumCropPixels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign
import kotlin.random.Random

/**
 * Every adjustment the crop's pinch and drag make can be made one step at a time, without a gesture, and every step
 * stays inside the clamps the gestures use. `IdentityImageCropDialogTest` proves the steps are reachable through the
 * visible controls and the crop area's TalkBack actions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IdentityImageCropStepCoverageTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    /** From any crop, shape and turn, a step keeps the zoom in range and a square selection on the picture. */
    @Test fun everyStepStaysInsideTheGestureClamps() {
        for (size in SOURCES) {
            for (turns in 0 until QUARTER_TURNS) {
                var crop = IdentityImageCrop(quarterTurnsClockwise = turns)
                // A seeded walk, so a failure replays, that zooms in more often than out to reach every clamp.
                val random = Random(turns)
                repeat(WALK_LENGTH) {
                    val step = WALK_WEIGHTED[random.nextInt(WALK_WEIGHTED.size)]
                    val next = crop.stepped(step, size)
                    val rect = next.rectFor(size)
                    assertTrue("$step left zoom ${next.zoom} out of range", next.zoom in 1f..IDENTITY_IMAGE_MAX_ZOOM)
                    val margin = minOf(rect.left, rect.top, 1f - rect.right, 1f - rect.bottom)
                    assertTrue("$step left $rect off the picture", margin >= 0f)
                    val widthPx = (rect.right - rect.left) * size.width
                    val heightPx = (rect.bottom - rect.top) * size.height
                    assertEquals("$step must keep the selection square", widthPx, heightPx, PIXEL_TOLERANCE)
                    assertTrue("$step left a crop too small to render", widthPx >= minimumCropPixels(size))
                    val changed = next.shows(size) != crop.shows(size)
                    val offered = crop.steppedOrNull(step, size)
                    assertEquals("$step must be offered exactly when it changes", next.takeIf { changed }, offered)
                    assertEquals("$step availability must match its effect", crop.canStep(step, size), changed)
                    crop = next
                }
            }
        }
    }

    /** Repeating any step reaches its clamp in a few taps, after which the step is unavailable and changes nothing. */
    @Test fun repeatingAStepReachesItsClampAndThenStops() {
        // A panorama is left out: a tenth of the mask is a small share of its width, so crossing it takes many taps.
        for (size in SOURCES.take(PHOTO_SOURCES)) {
            for (step in IdentityImageCropStep.entries) {
                var crop = IdentityImageCrop(zoom = START_ZOOM)
                var taps = 0
                while (crop.canStep(step, size)) {
                    crop = crop.stepped(step, size)
                    taps++
                    assertTrue("$step on $size never reached its clamp", taps <= MAX_TAPS_TO_CLAMP)
                }
                assertFalse(crop.canStep(step, size))
                val past = crop.stepped(step, size)
                assertEquals("$step past its clamp must change nothing", crop.shows(size), past.shows(size))
            }
        }
    }

    /** On a small picture Zoom in stops at the smallest square the renderer still publishes, under every turn. */
    @Test fun zoomingInASmallPictureStopsAtACropThatRenders() {
        for (size in SMALL_SOURCES) {
            for (turns in 0 until QUARTER_TURNS) {
                var crop = IdentityImageCrop(quarterTurnsClockwise = turns)
                var taps = 0
                while (true) {
                    crop = crop.steppedOrNull(IdentityImageCropStep.ZoomIn, size) ?: break
                    taps++
                    assertTrue("Zoom in on $size never reached its clamp", taps <= MAX_TAPS_TO_CLAMP)
                }
                val rect = crop.rectFor(size)
                val sidePx = minOf(rect.width * size.width, rect.height * size.height)
                assertTrue("the last zoom offered on $size leaves $sidePx px", sidePx >= minimumCropPixels(size))
            }
        }
    }

    /** A move offered while zoomed in, taken after zooming out pressed the picture against that edge, is no step. */
    @Test fun aMoveThatOnlyPullsBackAStaleFocusIsNotAStep() {
        val size = EditorPixelSize(SOURCE_LONG, SOURCE_SHORT)
        var crop = IdentityImageCrop(zoom = START_ZOOM)
        repeat(MAX_TAPS_TO_CLAMP) { crop = crop.steppedOrNull(IdentityImageCropStep.MoveLeft, size) ?: crop }
        val zoomedOut = crop.zoomedBy(1f / START_ZOOM, size)
        val rect = zoomedOut.rectFor(size)
        assertTrue("zooming out must leave the focus past the edge", zoomedOut.focusX > (rect.left + rect.right) / 2)
        assertNotEquals(zoomedOut, zoomedOut.stepped(IdentityImageCropStep.MoveLeft, size))
        assertNull("pulling the focus back is no move", zoomedOut.steppedOrNull(IdentityImageCropStep.MoveLeft, size))
        assertNotNull("the other way still moves", zoomedOut.steppedOrNull(IdentityImageCropStep.MoveRight, size))
    }

    /** A move takes the picture the way its arrow points on screen under every quarter turn, a tenth of the mask. */
    @Test fun movesFollowTheScreenUnderEveryTurn() {
        val size = EditorPixelSize(SOURCE_LONG, SOURCE_SHORT)
        for (turns in 0 until QUARTER_TURNS) {
            val crop = IdentityImageCrop(zoom = START_ZOOM, quarterTurnsClockwise = turns)
            for ((step, picture) in MOVES) {
                // The mask stays put, so the selection travels against the picture: opposite on screen, then turned
                // back into the source's own axes.
                val (sourceX, sourceY) = counterClockwise(-picture.first, -picture.second, turns)
                val moved = crop.stepped(step, size)
                val dxPx = (moved.focusX - crop.focusX) * size.width
                val dyPx = (moved.focusY - crop.focusY) * size.height
                assertEquals("$step at $turns turns, horizontal", sourceX, sign(dxPx).toInt())
                assertEquals("$step at $turns turns, vertical", sourceY, sign(dyPx).toInt())
                val squarePx = min(size.width, size.height) / START_ZOOM
                val travelled = abs(dxPx) + abs(dyPx)
                assertEquals("$step must move a tenth of the mask", squarePx / TENTHS, travelled, PIXEL_TOLERANCE)
            }
        }
    }

    /** Each step has its own label and control tag, a zoom step announces the new zoom and a move its direction. */
    @Test fun everyStepIsNamedAndAnnouncesItsResult() {
        val steps = IdentityImageCropStep.entries
        val labels = steps.map { resources.getString(it.label) }.filter { it.isNotBlank() }.toSet()
        assertEquals(steps.size, labels.size)
        assertEquals(steps.size, steps.map { it.testTag }.toSet().size)
        val zoomedIn = IdentityImageCrop.Centered.stepped(IdentityImageCropStep.ZoomIn, SOURCES.first())
        assertEquals(
            resources.getString(R.string.media_viewer_image_scale, ZOOMED_IN_PERCENT),
            identityImageCropStepAnnouncement(IdentityImageCropStep.ZoomIn, zoomedIn, resources),
        )
        val moves = MOVES.map { (step, _) -> identityImageCropStepAnnouncement(step, zoomedIn, resources) }
        val distinct = moves.filter { it.isNotBlank() }.toSet()
        assertEquals("each move must announce its own direction", MOVES.size, distinct.size)
        MOVES.forEachIndexed { index, (step, _) -> assertNotEquals(resources.getString(step.label), moves[index]) }
    }

    /** What the mask shows: the selected square and the zoom it is drawn at. */
    private fun IdentityImageCrop.shows(size: EditorPixelSize) = rectFor(size) to zoom

    /** Turns a screen vector back by [turns] quarter turns, into the axes of a source shown turned clockwise. */
    private fun counterClockwise(
        x: Int,
        y: Int,
        turns: Int,
    ): Pair<Int, Int> {
        var vector = x to y
        repeat(turns) { vector = vector.second to -vector.first }
        return vector
    }

    private companion object {
        const val QUARTER_TURNS = 4
        const val WALK_LENGTH = 120
        const val START_ZOOM = 2f
        const val MAX_TAPS_TO_CLAMP = 12
        const val TENTHS = 10f
        const val PIXEL_TOLERANCE = 0.01f
        const val SOURCE_LONG = 400
        const val SOURCE_SHORT = 300
        const val ZOOMED_IN_PERCENT = 125

        /** The leading [SOURCES] shaped like ordinary photos. */
        const val PHOTO_SOURCES = 3

        /** Every step, with zooming in listed twice so a walk spends time zoomed in, where moves have room. */
        val WALK_WEIGHTED = IdentityImageCropStep.entries + IdentityImageCropStep.ZoomIn

        /** Wide, tall, square and extreme pictures. */
        val SOURCES =
            listOf(
                EditorPixelSize(SOURCE_LONG, SOURCE_SHORT),
                EditorPixelSize(SOURCE_SHORT, SOURCE_LONG),
                EditorPixelSize(SOURCE_SHORT, SOURCE_SHORT),
                EditorPixelSize(SOURCE_LONG * 10, SOURCE_SHORT),
            )

        /** Pictures small enough that 8x would leave fewer pixels than the renderer publishes. */
        val SMALL_SOURCES =
            listOf(
                EditorPixelSize(128, 128),
                EditorPixelSize(100, 75),
                EditorPixelSize(90, 255),
                EditorPixelSize(40, 33),
            )

        /** Each move and the screen direction its arrow sends the picture, with y pointing down. */
        val MOVES =
            listOf(
                IdentityImageCropStep.MoveLeft to (-1 to 0),
                IdentityImageCropStep.MoveUp to (0 to -1),
                IdentityImageCropStep.MoveDown to (0 to 1),
                IdentityImageCropStep.MoveRight to (1 to 0),
            )
    }
}
