package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Palette entry above a retained command, with the composer and keyboard stationary. */
class ComposerSuggestionOpenTimingTest {
    /** Replay the two missing samples between the first and fourth ticks of the recorded 60 Hz reveal. */
    @Test
    fun openingMovesImmediatelyAndSkipsAtMostOneCommandRowAcrossTheGap() {
        val motion = TargetBasedAnimation(composerSuggestionOpenTween(1f), Float.VectorConverter, 0f, 1f)
        assertEquals(240_000_000L, motion.durationNanos)
        val frames = (0..15).map { frame -> motion.getValueFromNanos(frame * 1_000_000_000L / 60) }
        assertEquals(0f, frames.first(), 0f)
        assertEquals(1f, frames.last(), 0f)

        // The recorded top edge travels 887 px including scale. The first 36 px clear scale and padding.
        val travel = 887f
        val rowHeight = 189f
        assertTrue("The first tick should expose the outline", frames[1] * travel > 36f)
        frames.zipWithNext { from, to ->
            assertTrue("Each frame should advance", to > from)
            assertTrue("A normal tick crossed half a row", (to - from) * travel < rowHeight / 2)
        }
        assertTrue("Skipped several commands on reopen", (frames[4] - frames[1]) * travel <= rowHeight)
    }

    /** Reopening during collapse traverses only the remaining distance within the proportional time. */
    @Test
    fun interruptedReopenStartsFromTheVisibleFraction() {
        val motion = TargetBasedAnimation(composerSuggestionOpenTween(0.25f), Float.VectorConverter, 0.75f, 1f)
        assertEquals(60_000_000L, motion.durationNanos)
        assertEquals(0.75f, motion.getValueFromNanos(0), 0f)
        assertTrue(motion.getValueFromNanos(30_000_000L) in 0.8f..0.95f)
        assertEquals(1f, motion.getValueFromNanos(motion.durationNanos), 0f)
    }
}
