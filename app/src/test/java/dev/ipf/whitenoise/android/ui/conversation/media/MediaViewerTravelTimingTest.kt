package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** The recorded square expands from 441 to 1080 pixels, then returns to the same tile. */
class MediaViewerTravelTimingTest {
    private val source = Rect(53f, 353f, 494f, 794f)
    private val viewport = Size(1080f, 2400f)
    private val fitted = Rect(0f, 660f, 1080f, 1740f)
    private val travel = fitted.width - source.width

    /** Replay the sample gap seen on cold open and bound the skipped distance. */
    @Test
    fun openingSpreadsTravelAcrossSixtyHertzFrames() {
        val frames = sample(closing = false, durationMillis = APP_MOTION_OPEN_MILLIS)
        assertEquals(source, frames.first())
        assertEquals(fitted, frames.last())
        assertSmoothSteps(frames, direction = 1f)
        // The cold recording showed sample 1 followed directly by sample 4.
        assertTrue("Two missing samples must not skip the opening", frames[4].width - frames[1].width < travel / 5)
    }

    /** Check both the normal return and the missing second sample seen in the recording. */
    @Test
    fun closingSpreadsTravelAcrossSixtyHertzFrames() {
        val frames = sample(closing = true, durationMillis = APP_MOTION_CLOSE_MILLIS)
        assertEquals(fitted, frames.first())
        assertEquals(source, frames.last())
        assertSmoothSteps(frames, direction = -1f)
        // The first return held sample 1 and skipped sample 2.
        assertTrue("One missing sample must not skip the return", frames[1].width - frames[3].width < travel / 5)
    }

    /** Evaluate the production curve and bounds at display intervals including the final frame. */
    private fun sample(
        closing: Boolean,
        durationMillis: Int,
    ): List<Rect> {
        val spec = mediaViewerTravelTween(closing, remaining = 1f)
        val start = if (closing) 1f else 0f
        val motion = TargetBasedAnimation(spec, Float.VectorConverter, start, 1f - start)
        assertEquals(durationMillis * 1_000_000L, motion.durationNanos)
        val frames = (durationMillis * 60 + 999) / 1_000
        return (0..frames).map { frame ->
            val progress = motion.getValueFromNanos(frame * 1_000_000_000L / 60)
            mediaViewerMotionBounds(source, viewport, progress)
        }
    }

    /** Bound simultaneous travel of the top edge and width relative to the measured endpoints. */
    private fun assertSmoothSteps(
        frames: List<Rect>,
        direction: Float,
    ) {
        frames.zipWithNext { from, to ->
            val widthStep = (to.width - from.width) * direction
            assertTrue("The square must keep moving toward its destination", widthStep > 0f)
            assertTrue("A frame covered ${widthStep / travel} of the travel", widthStep <= travel * 0.12f)
            val topStep = abs(to.top - from.top)
            assertTrue("The top edge must travel with the square", topStep <= 0.12f * (fitted.top - source.top))
        }
    }
}
