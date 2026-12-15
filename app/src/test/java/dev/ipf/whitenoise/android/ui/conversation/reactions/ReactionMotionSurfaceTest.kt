package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReactionSummary
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real row and summary mounts protect layout phase reads and the first-chip host transition. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
class ReactionMotionSurfaceTest {
    @get:Rule val rule = createComposeRule(effectContext = NormalReactionMotionDurationScale)

    /** Viewport changes with no active effect recompose no reaction row and measure no chip target. */
    @Test fun idleViewportChangesDoNotRecomposeRowsOrMeasureTargets() {
        var viewport by mutableStateOf(Rect(0f, 0f, 360f, 640f))
        val compositions = IntArray(6)
        val owners = List(6) { LocalReactionMotion() }
        rule.setContent {
            WhiteNoiseTheme {
                Column {
                    repeat(6) { index ->
                        ReactionMotionRow(owners[index], viewportBoundsInWindow = { viewport }) {
                            SideEffect { compositions[index]++ }
                            MessageReactionSummary(
                                listOf(ReactionTally("👍", 1, true)),
                                false,
                                onClick = {},
                                localMotion = owners[index],
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val before = compositions.toList()
        repeat(4) { frame ->
            rule.runOnIdle { viewport = Rect(0f, frame * 10f, 360f, 640f) }
            rule.mainClock.advanceTimeByFrame()
        }
        rule.runOnIdle {
            assertEquals(before, compositions.toList())
            assertTrue(owners.all { it.targets.isEmpty() })
        }
    }

    /** The first summary measures a real glyph. Clipping it hands off to the chip for the rest of the effect. */
    @Test fun firstRealSummaryGetsATargetDuringItsEntranceAndRespectsClearViewport() {
        var tallies by mutableStateOf(emptyList<ReactionTally>())
        var viewport by mutableStateOf<Rect?>(null)
        val visibility = MutableTransitionState(false)
        lateinit var motion: LocalReactionMotion
        var source = Rect.Zero
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme {
                motion = rememberLocalReactionMotion("message", enabled = true)
                ReactionMotionRow(motion, viewportBoundsInWindow = { viewport }) {
                    Text("👍", Modifier.size(28.dp).reactionSourceBounds { source = it })
                    Spacer(Modifier.height(80.dp))
                    MessageReactionSummary(tallies, false, visibility, onClick = {}, localMotion = motion)
                }
            }
        }
        rule.waitForIdle()
        rule.runOnUiThread {
            assertFalse(source.isEmpty)
            motion.choose("👍", source)
            tallies = listOf(ReactionTally("👍", 1, true))
            motion.accept("👍", true, motion.takeOrigin("👍"))
            Snapshot.sendApplyNotifications()
        }
        rule.waitForIdle()
        assertTargetMeasuredDuringEntrance(visibility, motion)
        rule.onNodeWithTag("conversation.reaction.motion.active").assertExists()
        val accepted = rule.runOnIdle { checkNotNull(motion.effect) }
        rule.runOnIdle { viewport = Rect.Zero }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("conversation.reaction.motion.active").assertDoesNotExist()
        rule.runOnIdle { viewport = null }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            assertSame("The accepted chip still has its pulse", accepted, motion.effect)
            assertTrue(motion.progress.value < 1f)
            assertTrue(motion.targets["👍"]?.glyph == true)
            assertNull("A restored viewport cannot revive a partial flight", motion.flightTarget("👍"))
        }
        rule.onNodeWithTag("conversation.reaction.motion.active").assertDoesNotExist()
    }

    /** An initially clipped source stays on the chip. Only a fresh add can fly, until its target disappears. */
    @Test fun restoredSourceAndReplacedTargetNeverStartPartialFlights() {
        lateinit var motion: LocalReactionMotion
        val source = Rect(10f, 20f, 40f, 50f)
        val target = ReactionMotionTarget(Rect(100f, 300f, 114f, 314f))
        rule.mainClock.autoAdvance = false
        rule.setContent { motion = rememberLocalReactionMotion("message", enabled = true) }
        // Publish each change before the paused clock advances the effect and its visibility watcher.
        val clippedAdd =
            rule.runOnIdle {
                motion.viewport = Rect(0f, 80f, 360f, 520f)
                motion.targets["👍"] = target
                motion.accept("👍", true, source)
                Snapshot.sendApplyNotifications()
                checkNotNull(motion.effect)
            }
        rule.mainClock.advanceTimeUntil(timeoutMillis = 1_000L) { motion.progress.value > 0f }
        val visibleAdd =
            rule.runOnIdle {
                motion.viewport = Rect(0f, 0f, 360f, 520f)
                assertSame(clippedAdd, motion.effect)
                assertTrue(motion.progress.value < 1f)
                assertNull(motion.flightTarget("👍"))
                motion.accept("👍", true, source)
                Snapshot.sendApplyNotifications()
                checkNotNull(motion.effect)
            }
        rule.mainClock.advanceTimeUntil(timeoutMillis = 1_000L) { motion.progress.value > 0f }
        rule.runOnIdle {
            assertEquals(target, motion.flightTarget("👍"))
            motion.targets.remove("👍")
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            motion.targets["👍"] = target
            assertSame(visibleAdd, motion.effect)
            assertTrue(motion.progress.value < 1f)
            assertNull(motion.flightTarget("👍"))
        }
    }

    /** Steps up to ten frames until the summary is mid-entrance with a measured thumbs-up target, else fails. */
    private fun assertTargetMeasuredDuringEntrance(
        visibility: MutableTransitionState<Boolean>,
        motion: LocalReactionMotion,
    ) {
        var enteringWithTarget = false
        val samples = mutableListOf<String>()
        // Ten normal frames remain inside the existing 220ms reaction flight.
        for (frame in 0 until 10) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            rule.runOnIdle {
                samples += "frame=$frame current=${visibility.currentState} target=${visibility.targetState} " +
                    "idle=${visibility.isIdle} targetBounds=${motion.targets["👍"]} progress=${motion.progress.value}"
                enteringWithTarget = visibility.targetState &&
                    !visibility.currentState &&
                    !visibility.isIdle &&
                    motion.targets["👍"]?.bounds?.isEmpty == false
            }
            if (enteringWithTarget) break
        }
        assertTrue("the actual entering summary must measure its first target: $samples", enteringWithTarget)
    }
}

private object NormalReactionMotionDurationScale : MotionDurationScale {
    override val scaleFactor: Float = 1f
}
