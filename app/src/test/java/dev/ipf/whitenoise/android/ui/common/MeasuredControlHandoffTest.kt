package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Endpoint admission prevents previously hidden controls from reviving a stale decorative origin. */
class MeasuredControlHandoffTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun returningToPenUsesCloseClockAndCurveWhileComposerEntryKeepsOpenClock() =
        runTest {
            for (returning in listOf(false, true)) {
                val source = if (returning) "composer" else "pen"
                val target = if (returning) "pen" else "composer"
                val state = MeasuredControlHandoff(source, morphSurface = true, closeDestination = "pen")
                val from = Rect(10f, 100f, 110f, 150f)
                val to = Rect(20f, 200f, 220f, 250f)
                state.report(source, Any(), from)
                val request = state.prepare(target, true)
                state.report(target, Any(), to)
                val frames = BroadcastFrameClock()
                val animation = launch(frames) { state.animatePrepared(request) }
                runCurrent()
                frames.sendFrame(0L) // Native endpoint admission.
                runCurrent()
                frames.sendFrame(16_000_000L) // Animatable frame zero.
                runCurrent()
                frames.sendFrame(112_000_000L)
                runCurrent()
                val fraction =
                    if (returning) {
                        AppMotionCloseEasing.transform(96f / 230f)
                    } else {
                        AppMotionOpenEasing.transform(96f / 280f)
                    }
                assertEquals(
                    androidx.compose.ui.geometry
                        .lerp(from, to, fraction),
                    state.renderedBounds,
                )
                frames.sendFrame(246_000_000L) // Exactly 230 ms after animation frame zero.
                runCurrent()
                assertEquals(!returning, state.active)
                if (!returning) {
                    frames.sendFrame(296_000_000L)
                    runCurrent()
                    assertFalse(state.active)
                }
                animation.join()
            }
        }

    /** A newly created session can emerge from its measured launcher using the existing morph clock. */
    @Test fun firstPreparationAcceptsFiniteLauncherOriginOnlyOnce() {
        val state = MeasuredControlHandoff("floating", morphSurface = true)
        val launcher = Rect(280f, 600f, 328f, 648f)
        state.prepare("floating", true, entranceOrigin = launcher)
        assertTrue(state.active)
        assertTrue(state.entranceActive)
        assertEquals(launcher, state.renderedBounds)
        assertEquals(24f, state.renderedRadius, 0f)
        state.finish()
        state.prepare("floating", true, entranceOrigin = launcher)
        assertFalse(state.active)
        assertFalse(state.entranceActive)
    }

    /** A rapid route change keeps a genuine intermediate opacity on the captured shared clock. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun activeEntranceContinuationRetainsItsPresentationKindAndOpacity() =
        runTest {
            val state = MeasuredControlHandoff("floating", morphSurface = true)
            val request = state.prepare("floating", true, entranceOrigin = Rect(280f, 600f, 328f, 648f))
            assertEquals(0f, state.renderedDecorationAlpha, 0f)
            state.report("floating", Any(), Rect(160f, 500f, 328f, 548f))
            state.reportSurface("floating", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 1f))
            val frames = BroadcastFrameClock()
            val animation = launch(frames) { state.animatePrepared(request) }
            runCurrent()
            frames.sendFrame(0L)
            runCurrent()
            frames.sendFrame(16_000_000L)
            runCurrent()
            frames.sendFrame(112_000_000L)
            runCurrent()
            val origin = state.renderedBounds
            val alpha = state.renderedDecorationAlpha
            assertTrue(alpha > 0f && alpha < 1f)
            state.prepare("floating", true, continueActiveMotion = true)
            animation.cancelAndJoin()
            assertTrue(state.entranceActive)
            assertEquals(origin, state.renderedBounds)
            assertEquals(alpha, state.renderedDecorationAlpha, 0f)
            state.finish()
            assertFalse(state.entranceActive)
        }

    /** Provider prompts use the normal inline handoff, not the floating entrance's whole-control fade. */
    @Test fun ownerChangeDuringEntranceUsesNormalControlHandoff() {
        val state = MeasuredControlHandoff("floating", morphSurface = true)
        state.prepare("floating", true, entranceOrigin = Rect(280f, 600f, 328f, 648f))
        state.report("floating", Any(), Rect(160f, 500f, 328f, 548f))
        state.reportSurface("floating", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 1f))
        assertTrue(state.entranceActive)
        val before = state.renderedBounds
        state.report("composer", Any(), Rect(180f, 600f, 328f, 648f))
        state.reportSurface("composer", ControlMorphSurface(Color.Transparent, null, 0f, 0f, 0f))
        state.prepare("composer", true, continueActiveMotion = true)
        assertTrue("Changing owner still uses the measured master handoff", state.active)
        assertFalse("Inline commands do not inherit the floating entrance fade", state.entranceActive)
        assertEquals(before, state.renderedBounds)
    }

    /** Missing geometry, reduced motion and lock exclusions never revive a later launcher entry. */
    @Test fun excludedOrMissingLauncherEntrySettlesWithoutRevival() {
        val launcher = Rect(280f, 600f, 328f, 648f)
        val reduced = MeasuredControlHandoff("floating", morphSurface = true)
        reduced.prepare("floating", false, entranceOrigin = launcher)
        assertFalse(reduced.active)
        reduced.prepare("floating", true, entranceOrigin = launcher)
        assertFalse(reduced.active)
        val hidden = MeasuredControlHandoff(null, morphSurface = true)
        hidden.prepare(null, true, entranceOrigin = launcher)
        assertFalse(hidden.active)
        val missing = MeasuredControlHandoff("floating", morphSurface = true)
        missing.prepare("floating", true)
        missing.prepare("floating", true, entranceOrigin = launcher)
        assertFalse(missing.active)
        val invalid = MeasuredControlHandoff("floating", morphSurface = true)
        invalid.prepare("floating", true, entranceOrigin = Rect(Float.NaN, 0f, 48f, 48f))
        assertFalse(invalid.active)
    }

    /** Entering from search/selection with no current FAB uses direct presentation. */
    @Test fun disposedSourceCannotAdmitALaterTransition() {
        val handoff = MeasuredControlHandoff("fab")
        val token = Any()
        handoff.report("fab", token, Rect(250f, 600f, 306f, 656f))
        handoff.remove("fab", token)
        assertNull(handoff.captureOrigin())
    }

    /** A late disposal callback cannot remove the geometry reported by its replacement. */
    @Test fun replacementOwnsItsMeasuredOrigin() {
        val handoff = MeasuredControlHandoff("fab")
        val old = Any()
        val current = Any()
        val bounds = Rect(190f, 480f, 246f, 536f)
        handoff.report("fab", old, Rect(250f, 600f, 306f, 656f))
        handoff.report("fab", current, bounds)
        handoff.remove("fab", old)
        assertEquals(bounds, handoff.captureOrigin())
    }

    /** A committed morph starts at the exact source before the destination's first layout frame. */
    @Test fun firstFrameUsesMeasuredSourceWithoutStretchingOrWaitingForAnimation() {
        val state = MeasuredControlHandoff("pen", morphSurface = true)
        val pen = Rect(280f, 600f, 336f, 656f)
        state.report("pen", Any(), pen)
        state.reportSurface("pen", ControlMorphSurface(Color.Black, Color.White, 16f, 1f))
        state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
        state.prepare("editor", true)
        assertTrue(state.active)
        assertEquals(pen, state.renderedBounds)
        assertEquals(16f, state.renderedRadius, 0f)
        state.finish()
        assertFalse(state.active)
        assertNull(state.renderedBounds)
    }

    /** A route change may continue active command motion, but cannot animate an already settled owner. */
    @Test fun sameOwnerContinuationPreservesCurrentOriginAndDoesNotReviveSettledMotion() {
        val state = phaseFixture()
        state.prepare("editor", true)
        val origin = state.renderedBounds
        val radius = state.renderedRadius
        val alpha = state.renderedDecorationAlpha
        state.prepare("editor", true, continueActiveMotion = true)
        assertTrue(state.active)
        assertEquals(origin, state.renderedBounds)
        assertEquals(radius, state.renderedRadius, 0f)
        assertEquals(alpha, state.renderedDecorationAlpha, 0f)
        state.finish()
        state.prepare("editor", true, continueActiveMotion = true)
        assertFalse(state.active)
        assertNull(state.renderedBounds)
    }

    /** Reduced motion and privacy/route exclusions discard the bridge synchronously. */
    @Test fun disabledOrMissingDestinationSettlesImmediatelyAndCannotRevive() {
        val state = MeasuredControlHandoff("pen", morphSurface = true)
        state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
        state.prepare("editor", true)
        state.prepare("pen", false)
        assertFalse(state.active)
        assertNull(state.renderedBounds)
        state.prepare(null, true)
        state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
        assertNull(state.renderedBounds)
    }

    /** Destination actions cannot appear on the source's first frame; reduced motion stays usable. */
    @Test fun liveContentUsesContainerClockAndSettlesWithInput() {
        val state = MeasuredControlHandoff("pen", morphSurface = true)
        state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
        state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
        state.reportSurface("pen", ControlMorphSurface(Color.Black, Color.White, 16f, 1f, 1f))
        state.reportSurface("editor", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 0f))
        state.prepare("editor", true)
        assertEquals(0f, state.renderedContentAlpha, 0f)
        state.finish()
        assertEquals(1f, state.renderedContentAlpha, 0f)
        state.prepare("pen", false)
        assertEquals(1f, state.renderedContentAlpha, 0f)
    }

    /** A finish between composition and drawing keeps target chrome until its exact commit. */
    @Test fun targetArtworkSurvivesFinishUntilSettledCompositionAcknowledges() {
        val state = phaseFixture()
        state.prepare("editor", true)
        state.finish()
        val token = state.retirementToken
        assertFalse(state.active)
        assertNull(state.renderedBounds)
        assertTrue(state.presentationActive)
        assertEquals(Rect(12f, 550f, 348f, 656f), state.presentationBounds)
        assertEquals(24f, state.presentationRadius, 0f)
        assertEquals(0f, state.presentationDecorationAlpha, 0f)
        assertEquals(1f, state.renderedContentAlpha, 0f)
        state.report("editor", Any(), Rect(12f, 520f, 348f, 626f))
        assertEquals(Rect(12f, 520f, 348f, 626f), state.presentationBounds)
        state.finish()
        assertTrue(token === state.retirementToken)
        state.acknowledgeRetirement(null, "editor")
        assertTrue(state.presentationActive)
        state.acknowledgeRetirement(token, "pen")
        assertTrue(state.presentationActive)
        state.acknowledgeRetirement(token, "editor")
        assertFalse(state.presentationActive)
        assertNull(state.presentationBounds)
    }

    /** Gesture finish targets the new pen, and a stale commit cannot retire a newer reversal. */
    @Test fun reversalInvalidatesOldPresentationAcknowledgment() {
        val state = phaseFixture()
        state.prepare("editor", true)
        state.finish()
        val old = state.retirementToken
        state.prepare("pen", true)
        assertNull(state.retirementToken)
        state.acknowledgeRetirement(old, "editor")
        assertTrue(state.active)
        state.finish()
        val current = state.retirementToken
        assertTrue(current !== old)
        assertEquals(Rect(280f, 600f, 336f, 656f), state.presentationBounds)
        assertEquals(16f, state.presentationRadius, 0f)
        assertEquals(1f, state.presentationDecorationAlpha, 0f)
        state.acknowledgeRetirement(old, "pen")
        assertTrue(state.presentationActive)
        state.acknowledgeRetirement(current, "pen")
        assertFalse(state.presentationActive)
    }

    /** Hidden/disabled routes and target removal never leave a retained drawing behind. */
    @Test fun removedOrExcludedTargetClearsPendingArtwork() {
        val state = phaseFixture()
        state.prepare("editor", true)
        state.finish()
        state.prepare(null, true)
        assertFalse(state.presentationActive)
        state.prepare("pen", false)
        assertFalse(state.presentationActive)
        val removable = MeasuredControlHandoff("pen", morphSurface = true)
        val token = Any()
        removable.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
        removable.report("editor", token, Rect(12f, 550f, 348f, 656f))
        removable.reportSurface("editor", ControlMorphSurface(Color.Black, Color.White, 24f, 1f))
        removable.prepare("editor", true)
        removable.finish()
        assertTrue(removable.presentationActive)
        removable.remove("editor", token)
        assertFalse(removable.presentationActive)
        assertNull(removable.presentationBounds)
    }

    /** Fill, border, and stroke interpolate smoothly across the morph instead of snapping on Frame 1. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun renderedSurfaceInterpolatesFillBorderAndStrokeAcrossFraction() =
        runTest {
            val state = MeasuredControlHandoff("pen", morphSurface = true)
            val fromSurface = ControlMorphSurface(Color.Black, Color.White, 16f, 1f, 1f)
            val toSurface = ControlMorphSurface(Color.White, Color.Black, 24f, 3f, 0f)
            state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
            state.reportSurface("pen", fromSurface)
            state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
            state.reportSurface("editor", toSurface)
            val request = state.prepare("editor", true)
            assertEquals(Color.Black, state.renderedSurface?.fill)
            assertEquals(Color.White, state.renderedSurface?.border)
            assertEquals(1f, state.renderedSurface?.stroke ?: 0f, 0f)
            val frames = BroadcastFrameClock()
            val animation = launch(frames) { state.animatePrepared(request) }
            runCurrent()
            frames.sendFrame(0L)
            runCurrent()
            frames.sendFrame(16_000_000L)
            runCurrent()
            frames.sendFrame(112_000_000L)
            runCurrent()
            val fraction = AppMotionOpenEasing.transform(96f / 280f)
            val mid = checkNotNull(state.renderedSurface)
            assertEquals(
                androidx.compose.ui.graphics
                    .lerp(Color.Black, Color.White, fraction),
                mid.fill,
            )
            assertEquals(
                androidx.compose.ui.graphics
                    .lerp(Color.White, Color.Black, fraction),
                mid.border,
            )
            assertEquals(1f + (3f - 1f) * fraction, mid.stroke, 1e-4f)
            frames.sendFrame(320_000_000L)
            runCurrent()
            animation.join()
        }

    @Test fun wholePixelCutoutShrinksFractionalBoundsInwardAndRejectsSubPixelRects() {
        assertEquals(Rect(11f, 21f, 50f, 60f), wholePixelCutout(Rect(10.2f, 20.4f, 50.8f, 60.6f)))
        assertEquals(Rect(10f, 20f, 50f, 60f), wholePixelCutout(Rect(10f, 20f, 50f, 60f)))
        assertNull(wholePixelCutout(Rect(10.2f, 20.4f, 10.8f, 60.6f)))
        assertNull(wholePixelCutout(Rect(10.2f, 20.4f, 50.8f, 20.9f)))
    }

    /** Phase-separated FAB-to-composer morph keeps composer content hidden while compact and reverses continuously. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun separateContentFadeHidesComposerTextInsideCompactPenAndReversesContinuously() =
        runTest {
            val state =
                MeasuredControlHandoff("pen", morphSurface = true, closeDestination = "pen", separateContentFade = true)
            state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
            state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
            state.reportSurface("pen", ControlMorphSurface(Color.Black, Color.White, 16f, 1f, 1f))
            state.reportSurface("editor", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 0f))
            val request = state.prepare("editor", true)
            val frames = BroadcastFrameClock()
            val animation = launch(frames) { state.animatePrepared(request) }
            runCurrent()
            frames.sendFrame(0L)
            runCurrent()
            frames.sendFrame(16_000_000L) // Animatable frame 0
            runCurrent()
            frames.sendFrame(64_000_000L) // 48ms: fraction ~ 0.421, container still compact around pen
            runCurrent()
            assertEquals(
                "Composer content must stay hidden while morphing out of the pen",
                0f,
                state.renderedContentAlpha,
                0f,
            )
            assertTrue("Pen decoration should still be fading cleanly", state.renderedDecorationAlpha in 0.1f..0.8f)
            frames.sendFrame(80_000_000L) // 64ms: fraction ~ 0.565, container expanded
            runCurrent()
            val midContent = state.renderedContentAlpha
            val midPen = state.renderedDecorationAlpha
            assertTrue("Composer content begins revealing once container expands", midContent > 0f && midContent < 1f)
            assertTrue("Pen decoration remains visible while fading out", midPen > 0.06f && midPen < 0.5f)
            state.prepare("pen", true)
            animation.cancelAndJoin()
            assertEquals(
                "Reversing must preserve exact live content alpha",
                midContent,
                state.renderedContentAlpha,
                1e-4f,
            )
            assertEquals(
                "Reversing must preserve exact live pen alpha",
                midPen,
                state.renderedDecorationAlpha,
                1e-4f,
            )
            state.finish()
        }

    /** Reopening mid-close never shows the remounted editor at the closing content's partial opacity. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun reopeningMidCloseRevealsRemountedContentFromZero() =
        runTest {
            val state =
                MeasuredControlHandoff(
                    "editor",
                    morphSurface = true,
                    closeDestination = "pen",
                    separateContentFade = true,
                )
            state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
            state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
            state.reportSurface("pen", ControlMorphSurface(Color.Black, Color.White, 16f, 1f, 1f))
            state.reportSurface("editor", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 0f))
            val closing = state.prepare("pen", true)
            val closeFrames = BroadcastFrameClock()
            val close = launch(closeFrames) { state.animatePrepared(closing) }
            runCurrent()
            closeFrames.sendFrame(0L)
            runCurrent()
            closeFrames.sendFrame(16_000_000L)
            runCurrent()
            closeFrames.sendFrame(32_000_000L)
            runCurrent()
            val partial = state.renderedContentAlpha
            assertTrue("Early close shows partly faded content, not $partial", partial > 0f && partial < 1f)
            val firstPen = state.renderedDecorationAlpha
            assertTrue("The pen appears on the first moving frame", firstPen > 0f)
            closeFrames.sendFrame(64_000_000L)
            runCurrent()
            val wide = checkNotNull(state.renderedBounds)
            val pen = state.renderedDecorationAlpha
            assertTrue(wide.width > 320f)
            assertTrue(pen > firstPen && pen < 1f)
            val reopening = state.prepare("editor", true)
            close.cancelAndJoin()
            assertEquals("The remounted editor starts hidden", 0f, state.renderedContentAlpha, 0f)
            val frames = BroadcastFrameClock()
            val reopen = launch(frames) { state.animatePrepared(reopening) }
            runCurrent()
            frames.sendFrame(0L)
            runCurrent()
            frames.sendFrame(16_000_000L)
            runCurrent()
            assertEquals(wide, state.renderedBounds)
            assertEquals(pen, state.renderedDecorationAlpha, 0f)
            assertEquals("The first animation sample stays hidden", 0f, state.renderedContentAlpha, 0f)
            repeat(6) { index ->
                frames.sendFrame((index + 2) * 16_000_000L)
                runCurrent()
                val filled = state.renderedDecorationAlpha > 0f || state.renderedContentAlpha > 0f
                assertTrue("A reversal never leaves an empty outline", filled)
            }
            assertTrue(state.renderedContentAlpha > 0f)
            reopen.cancelAndJoin()
            state.finish()
        }

    /** An interruption before the close moves has no pen to fade out and no compact phase. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun reversingBeforeTheFirstCloseStepRevealsContentWithTheFirstMovement() =
        runTest {
            val state =
                MeasuredControlHandoff(
                    "editor",
                    morphSurface = true,
                    closeDestination = "pen",
                    separateContentFade = true,
                )
            state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
            state.reportSurface("editor", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 0f))
            state.prepare("pen", true)
            state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
            state.reportSurface("pen", ControlMorphSurface(Color.Black, Color.White, 16f, 1f, 1f))
            val reopening = state.prepare("editor", true)
            val frames = BroadcastFrameClock()
            val reopen = launch(frames) { state.animatePrepared(reopening) }
            runCurrent()
            frames.sendFrame(0L)
            runCurrent()
            frames.sendFrame(16_000_000L)
            runCurrent()
            assertEquals(0f, state.renderedContentAlpha, 0f)
            assertEquals(0f, state.renderedDecorationAlpha, 0f)
            frames.sendFrame(32_000_000L)
            runCurrent()
            val first = state.renderedContentAlpha
            assertTrue(first > 0f && first < 1f)
            assertEquals(0f, state.renderedDecorationAlpha, 0f)
            frames.sendFrame(48_000_000L)
            runCurrent()
            assertTrue(state.renderedContentAlpha > first && state.renderedContentAlpha < 1f)
            reopen.cancelAndJoin()
            state.finish()
        }

    private fun phaseFixture() =
        MeasuredControlHandoff("pen", morphSurface = true).also { state ->
            state.report("pen", Any(), Rect(280f, 600f, 336f, 656f))
            state.report("editor", Any(), Rect(12f, 550f, 348f, 656f))
            state.reportSurface("pen", ControlMorphSurface(Color.Black, Color.White, 16f, 1f, 1f))
            state.reportSurface("editor", ControlMorphSurface(Color.Black, Color.White, 24f, 1f, 0f))
        }
}
