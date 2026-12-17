package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageBackdrop
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalFocusedMessageBackdrop
import dev.ipf.whitenoise.android.ui.conversation.messages.editChromeAlpha
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** Verifies message-edit bubble flight lifecycle, geometry interpolation, reduced motion, and cancellation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerEditMotionTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun editFlightGlidesFromBubbleToComposerAndClearsOnCompletion() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (editMotion, layout) = mountEditMotionHost(sendMotion, editingId, mutableStateOf(true), observed)
        editMotion.waitForImeRise = false
        configureComposerDestination(sendMotion)
        val source = sampleEditSource("aa".repeat(32), "Edit me smoothly into the composer", layout)
        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            Snapshot.sendApplyNotifications()
        }
        assertTrue("Editor text must stay hidden while bubble copy is in flight", editMotion.hidesEditorText)
        assertTrue(
            "Composer pill stays hidden at flight start so no empty box appears before landing",
            editMotion.composerSurfaceAlpha == 0f,
        )

        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(COMPOSER_EDIT_MOTION_MILLIS * 3L / 4)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        val mid = observed.lastOrNull()
        assertNotNull("Flight should draw intermediate frames", mid)
        assertTrue("Mid-flight bounds should descend toward composer", checkNotNull(mid).bounds.top > 150f)
        assertTrue("Mid-flight shell should still be visible", mid.shellAlpha > 0f)
        assertTrue(
            "Composer pill should begin revealing smoothly as bubble approaches",
            editMotion.composerSurfaceAlpha > 0f,
        )

        composeRule.mainClock.advanceTimeBy(140)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        composeRule.mainClock.advanceTimeBy(200)
        composeRule.waitForIdle()
        assertFalse("Editor text must be revealed once edit flight settles", editMotion.hidesEditorText)
        assertTrue("Composer pill returns to full opacity once flight settles", editMotion.composerSurfaceAlpha == 1f)
        assertTrue("Final observed frames should fade shell before landing", observed.any { it.shellAlpha < 1f })
    }

    @Test
    fun editFlightSkipsWhenMotionDisabledAndClearsOnCancel() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val motionEnabled = mutableStateOf(false)
        val (editMotion, layout) = mountEditMotionHost(sendMotion, editingId, motionEnabled)
        editMotion.waitForImeRise = false
        val source = sampleEditSource("bb".repeat(32), "Cancelable message edit", layout)

        assertFalse("Reduced motion must not start edit flight", editMotion.start(source))
        assertFalse(editMotion.hidesEditorText)

        composeRule.runOnIdle {
            motionEnabled.value = true
            editingId.value = source.messageIdHex
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertTrue(editMotion.start(source))
            Snapshot.sendApplyNotifications()
        }
        assertTrue(editMotion.hidesEditorText)

        composeRule.runOnIdle {
            editingId.value = null
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertFalse("Cancelling edit mode must immediately clear active flight", editMotion.hidesEditorText)
    }

    /** Proves a no-IME edit starts immediately, fades the scrim and releases the backdrop. */
    @Test
    fun editFlightFallsBackCleanlyWithoutImeAndReleasesBackdrop() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        var sharedBackdrop: FocusedMessageBackdrop? = null
        val (editMotion, layout) =
            mountEditMotionHost(sendMotion, editingId, mutableStateOf(true), observed) {
                sharedBackdrop = LocalFocusedMessageBackdrop.current
            }
        configureComposerDestination(sendMotion)
        val backdrop = checkNotNull(sharedBackdrop) { "ComposerMotionHost must provide a shared backdrop" }
        val source = sampleEditSource("cc".repeat(32), "Fall back smoothly when no soft keyboard rises", layout)

        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            editMotion.attachHandoffScrim(Color.Black)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()

        val early = observed.last()
        assertTrue("Start moving before an IME reports insets", early.progress > 0f)
        assertTrue("Backdrop softens on the same clock", backdrop.presence in 0.01f..0.99f)
        composeRule.mainClock.advanceTimeBy(96)
        composeRule.onRoot().captureToImage()
        val late = observed.last()
        assertTrue(late.progress > early.progress)
        assertTrue(late.scrimAlpha < early.scrimAlpha)
        assertEquals(0f, backdrop.presence, 0.001f)
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.onRoot().captureToImage()
        assertEquals("No second flight after keyboard startup", 1f, editMotion.handoffProgress, 0.001f)
        stepUntilFlightClears(editMotion, maxSteps = 3)
        assertFalse("Flight must clear once animation finishes", editMotion.hidesEditorText)
        assertEquals("Shared backdrop blur must release to zero once flight ends", 0f, backdrop.presence, 0.001f)
        // Clearing the flight schedules removal. Compose disposes its backdrop lease on the next composition.
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag(COMPOSER_EDIT_OVERLAY_TAG).assertDoesNotExist()
        assertNull("Shared backdrop owner must clear once flight ends", backdrop.owner)
    }

    /** Final edit flight frame tracks live laid-out composer and editor bounds within alignment tolerance. */
    @Test
    fun editFlightLandsAtLiveComposerBoundsWithoutDropBack() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (editMotion, layout) = mountEditMotionHost(sendMotion, editingId, mutableStateOf(true), observed)
        configureComposerDestination(sendMotion)
        val expectedSurfaceTop = checkNotNull(sendMotion.sourceSurface?.boundsInWindow()).top
        val expectedEditorTop = checkNotNull(sendMotion.sourceEditor?.boundsInWindow()).top
        val source = sampleEditSource("ee".repeat(32), "Land cleanly at live composer", layout)

        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        // One large clock advance can remove the overlay without a single Android draw.
        stepUntilFlightClears(editMotion, maxSteps = 18)

        val landing = checkNotNull(observed.lastOrNull())
        assertTrue("The renderer must draw during travel", observed.any { it.progress > 0f && it.progress < 1f })
        assertEquals("The renderer must reach the endpoint", 1f, landing.progress, 0.001f)
        assertTrue(
            "Final landing frame must match live composer top ($expectedSurfaceTop), got ${landing.bounds.top}",
            abs(landing.bounds.top - expectedSurfaceTop) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX,
        )
        assertTrue(
            "Final landing editor top must match live editor ($expectedEditorTop), got ${landing.textTarget.top}",
            abs(landing.textTarget.top - expectedEditorTop) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX,
        )
    }

    /** Proves frame-0 chrome dismissal, keyboard-aligned bubble flight, and zero-tolerance landing. */
    @Test
    fun editFlightSynchronizesAllMovementsWithRisingImeAndLandsWithoutDropBack() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val imeBottom = mutableIntStateOf(0)
        val imeTarget = mutableIntStateOf(220)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        var sharedBackdrop: FocusedMessageBackdrop? = null
        val (editMotion, layout) =
            mountEditMotionHost(sendMotion, editingId, mutableStateOf(true), observed, imeBottom) {
                sharedBackdrop = LocalFocusedMessageBackdrop.current
            }
        val backdrop = checkNotNull(sharedBackdrop)
        editMotion.imeMetricsProvider = {
            EditImeMetrics(imeBottom.intValue, imeTarget.intValue, 0, null)
        }
        configureComposerDestination(sendMotion)
        val restingBottomTop = checkNotNull(sendMotion.sourceSurface?.boundsInWindow()).top
        val restingEditorTop = checkNotNull(sendMotion.sourceEditor?.boundsInWindow()).top
        val source = sampleEditSource("ff".repeat(32), "Glide smoothly in lockstep with rising keyboard", layout)

        composeRule.publishEditMotionState {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            editMotion.attachHandoffScrim(Color.Black)
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(64)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        editMotion.assertDescentInProgress()
        assertTrue(observed.last().bounds.top > source.frameBoundsOnScreen.top)
        assertTrue("Backdrop begins softening immediately on frame 0", backdrop.presence < 0.96f)
        assertEquals("Composer pill stays hidden before reveal window", 0f, editMotion.composerSurfaceAlpha, 0.001f)

        val raisedTop = restingBottomTop - 220f
        val raisedEditorTop = restingEditorTop - 220f
        val riseSteps = listOf(44, 110, 154, 198)
        stepSimulatedImeRise(editMotion, backdrop, imeTarget, imeBottom, targetPx = 220, steps = riseSteps)
        assertTrue("Bubble must never plunge to resting bottom", observed.maxOf { it.bounds.top } <= raisedTop + 25f)
        assertTrue("Composer chrome reveals before IME stops", editMotion.composerSurfaceAlpha > 0.5f)
        assertEquals(0f, editChromeAlpha(1f, handedOff = true, handoffProgress = editMotion.handoffProgress), 0.001f)

        assertSynchronizedImeLanding(
            editMotion,
            backdrop,
            imeBottom,
            observed,
            targetPx = 220,
            raisedTop = raisedTop,
            raisedEditorTop = raisedEditorTop,
        )
    }

    /** Proves a stalled IME past the tail budget eases onto live bounds instead of snapping down in one frame. */
    @Test
    fun editFlightSlowImeTailTimeoutReleasesWithoutSingleFrameDropBack() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val imeBottom = mutableIntStateOf(0)
        val imeTarget = mutableIntStateOf(0)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (editMotion, layout) = mountEditMotionHost(sendMotion, editingId, mutableStateOf(true), observed, imeBottom)
        editMotion.imeMetricsProvider = {
            EditImeMetrics(imeBottom.intValue, imeTarget.intValue, 0, null)
        }
        configureComposerDestination(sendMotion)
        val restingTop = checkNotNull(sendMotion.sourceSurface?.boundsInWindow()).top
        val restingEditorTop = checkNotNull(sendMotion.sourceEditor?.boundsInWindow()).top
        val source = sampleEditSource("11".repeat(32), "Slow keyboard tail timeout", layout)

        composeRule.publishEditMotionState {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.publishEditMotionState {
            imeTarget.intValue = 220
            imeBottom.intValue = 110
        }
        // Complete the main flight while IME stays stalled halfway (remainingLiftPx = 110).
        composeRule.mainClock.advanceTimeBy(COMPOSER_EDIT_MOTION_MILLIS + 32L)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        assertTrue("Keyboard projection is still needed", editMotion.flight != null)
        assertFalse("The native editor must already own the text", editMotion.hidesEditorText)
        val releaseStartIndex = observed.size - 1
        // Step frame-by-frame across the 350 ms tail wait + 110 ms smooth release until clear.
        stepUntilFlightClears(editMotion, maxSteps = 50)

        val tailFrames = observed.subList(releaseStartIndex, observed.size)
        assertTrue("Smooth release must draw intermediate frames", tailFrames.size >= 4)
        val maxFrameStep = tailFrames.zipWithNext { a, b -> abs(b.bounds.top - a.bounds.top) }.maxOrNull() ?: 0f
        assertTrue(
            "Slow-IME tail timeout must not snap down 110 px in one frame (maxStep=$maxFrameStep)",
            maxFrameStep < 45f,
        )
        val liveTop = restingTop - 110f
        val liveEditorTop = restingEditorTop - 110f
        val landing = tailFrames.last()
        assertTrue(
            "Final frame must align with live composer ($liveTop), got ${landing.bounds.top}",
            abs(landing.bounds.top - liveTop) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX,
        )
        assertTrue(
            "Final frame must align with live editor ($liveEditorTop), got ${landing.textTarget.top}",
            abs(landing.textTarget.top - liveEditorTop) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX,
        )
    }

    /** Proves taps during the scrim fade cannot fall through to transcript rows underneath. */
    @Test
    fun editOverlayConsumesTouchesWhileScrimVisible() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        var underlyingClicks = 0
        val (editMotion, layout) =
            mountEditMotionHost(sendMotion, editingId, mutableStateOf(true)) {
                Box(Modifier.fillMaxSize().clickable { underlyingClicks++ })
            }
        configureComposerDestination(sendMotion)
        val source = sampleEditSource("22".repeat(32), "Block stray taps over scrim", layout)

        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            editMotion.attachHandoffScrim(Color.Black)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.waitForIdle()

        composeRule.onRoot().performTouchInput { click(center) }
        composeRule.waitForIdle()
        assertEquals("Overlay must consume taps while scrim is visible", 0, underlyingClicks)

        composeRule.runOnIdle {
            editingId.value = null
            Snapshot.sendApplyNotifications()
        }
        // One frame runs the clear and the next removes the overlay, which hit-tests above the transcript until then.
        repeat(2) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag(COMPOSER_EDIT_OVERLAY_TAG).assertDoesNotExist()
        composeRule.onRoot().performTouchInput { click(center) }
        composeRule.waitForIdle()
        assertEquals("Underlying transcript receives taps again once overlay clears", 1, underlyingClicks)
    }

    /** Steps the clock a frame at a time until the flight clears, failing if it outlasts [maxSteps]. */
    private fun stepUntilFlightClears(
        editMotion: ComposerEditMotion,
        maxSteps: Int,
    ) {
        repeat(maxSteps) {
            composeRule.waitForIdle()
            if (editMotion.flight == null) return
            composeRule.onRoot().captureToImage()
            composeRule.mainClock.advanceTimeBy(16)
        }
        composeRule.waitForIdle()
        assertTrue("Flight must clear within stepped budget", editMotion.flight == null)
    }

    /** Lands the keyboard and asserts the last drawn frame matches the raised composer within alignment tolerance. */
    @Suppress("LongParameterList")
    private fun assertSynchronizedImeLanding(
        editMotion: ComposerEditMotion,
        backdrop: FocusedMessageBackdrop,
        imeBottom: MutableState<Int>,
        observed: List<ComposerEditFlightGeometry>,
        targetPx: Int,
        raisedTop: Float,
        raisedEditorTop: Float,
    ) {
        val beforeFinalInset = observed.size
        composeRule.runOnIdle {
            imeBottom.value = targetPx
            Snapshot.sendApplyNotifications()
        }
        stepUntilFlightClears(editMotion, maxSteps = 20)

        val settlingFrames = observed.drop(beforeFinalInset)
        assertTrue("The renderer must draw after the final inset changes", settlingFrames.isNotEmpty())
        assertTrue(
            "The flight must not drop while the final inset reaches layout",
            settlingFrames.all { it.bounds.top <= raisedTop + EDIT_SURFACE_ALIGN_TOLERANCE_PX },
        )
        val landing = settlingFrames.last()
        assertEquals("The final draw must see the settled inset", targetPx, landing.ime.imeBottomPx)
        assertTrue(
            "Final landing frame must match raised composer top ($raisedTop), got ${landing.bounds.top}",
            abs(landing.bounds.top - raisedTop) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX,
        )
        assertTrue(
            "Final landing editor top must match raised editor ($raisedEditorTop), got ${landing.textTarget.top}",
            abs(landing.textTarget.top - raisedEditorTop) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX,
        )
        assertFalse("Flight must clear cleanly once IME lands", editMotion.hidesEditorText)
        assertEquals("Composer pill reaches full opacity on completion", 1f, editMotion.composerSurfaceAlpha, 0.001f)
        assertEquals("Backdrop blur clears on completion", 0f, backdrop.presence, 0.001f)
        assertEquals(ComposerEditSurfaceTransform.Identity, editMotion.composerSurfaceTransform())
    }

    /** Raises simulated IME insets in steps while recording flight geometry, mimicking a platform keyboard rise. */
    private fun stepSimulatedImeRise(
        editMotion: ComposerEditMotion,
        backdrop: FocusedMessageBackdrop,
        imeTarget: MutableState<Int>,
        imeBottom: MutableState<Int>,
        targetPx: Int,
        steps: List<Int>,
    ) {
        var previousProgress = -1f
        for (step in steps) {
            composeRule.publishEditMotionState {
                imeTarget.value = targetPx
                imeBottom.value = step
            }
            composeRule.mainClock.advanceTimeBy(32)
            composeRule.waitForIdle()
            composeRule.onRoot().captureToImage()
            val progress = editMotion.handoffProgress
            if (previousProgress == 1f) {
                assertEquals("The landed bubble stays put while the keyboard finishes", 1f, progress, 0f)
            } else {
                assertTrue("Flight advances smoothly ($progress <= $previousProgress)", progress > previousProgress)
            }
            previousProgress = progress
            val expectedBackdrop = editBackdropPresence(progress)
            assertEquals(
                "Backdrop blur follows flight progress",
                expectedBackdrop,
                backdrop.presence,
                0.03f,
            )
        }
    }

    /** First genuine user draft change during IME wait must cancel the flight and reveal the real editor. */
    @Test
    fun userTypingDuringImeWaitImmediatelyRevealsRealEditor() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        var sharedBackdrop: FocusedMessageBackdrop? = null
        val (editMotion, layout) =
            mountEditMotionHost(sendMotion, editingId, mutableStateOf(true)) {
                sharedBackdrop = LocalFocusedMessageBackdrop.current
            }
        val backdrop = checkNotNull(sharedBackdrop)
        val source = sampleEditSource("dd".repeat(32), "Original text before typing", layout)

        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            editMotion.attachHandoffScrim(Color.Black)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32)
        composeRule.waitForIdle()
        assertTrue(editMotion.hidesEditorText)
        assertEquals(0f, editMotion.composerSurfaceAlpha, 0.001f)

        composeRule.runOnIdle {
            editMotion.onUserDraftChanged()
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertFalse("User typing must immediately reveal live editor text", editMotion.hidesEditorText)
        assertEquals(
            "User typing must immediately restore composer pill opacity",
            1f,
            editMotion.composerSurfaceAlpha,
            0.001f,
        )
        assertNull("User typing must immediately release backdrop blur ownership", backdrop.owner)
    }

    /** Checks for a single change in line wrapping before the editor controls appear. */
    @Test
    fun multilineReflowChangesLayoutOnlyOnceBeforeControlsAppear() {
        val frames = (0..100).map { useEditorWrapping(sameWrap = false, progress = it / 100f) }
        assertFalse(frames.first())
        assertTrue(frames.last())
        assertEquals(1, frames.zipWithNext().count { (before, after) -> before != after })
        assertTrue(useEditorWrapping(false, EDIT_COMPOSER_REVEAL_START))
        assertFalse(useEditorWrapping(true, 1f))
    }

    /** Checks that either text anchor keeps the original bubble padding until the keyboard rises. */
    @Test
    fun keyboardWakeIgnoresThePlaceholderInsetOnBothEdges() {
        val bubble = Rect(120f, 20f, 320f, 80f)
        val text = Rect(130f, 30f, 310f, 70f)
        val target = Rect(10f, 100f, 350f, 180f)
        val draft = Rect(105f, 110f, 250f, 160f)
        val moving = editFlightBounds(bubble, target, 0.25f, 0f)
        assertEquals(moving, editTextViewport(moving, target, draft, 0f))
        assertEquals(draft, editTextViewport(target, target, draft, 1f))
        assertEquals(moving.top + 5f, editTextViewport(moving, target, draft, 0.5f).top, 0.01f)
        assertEquals(moving.left + 10f, editTextAnchorX(bubble, text, target, draft, moving, false, 0f), 0.01f)
        assertEquals(moving.right - 10f, editTextAnchorX(bubble, text, target, draft, moving, true, 0f), 0.01f)
        assertEquals(draft.left, editTextAnchorX(bubble, text, target, draft, target, false, 1f), 0.01f)
        assertEquals(draft.right, editTextAnchorX(bubble, text, target, draft, target, true, 1f), 0.01f)
    }

    private fun mountEditMotionHost(
        sendMotion: ComposerSendMotion,
        editingId: MutableState<String?>,
        motionEnabled: MutableState<Boolean>,
        observed: MutableList<ComposerEditFlightGeometry>? = null,
        imeBottomPx: MutableState<Int>? = null,
        onHostContent: (@Composable () -> Unit)? = null,
    ): Pair<ComposerEditMotion, TextLayoutResult> {
        var editMotionRef: ComposerEditMotion? = null
        var layoutRef: TextLayoutResult? = null
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides motionEnabled.value,
                    LocalComposerEditGeometryObserver provides observed?.let { list -> { list += it } },
                ) {
                    ComposerMotionHost(sendMotion, editingId.value, motionEnabled.value) {
                        editMotionRef = LocalComposerEditMotion.current
                        onHostContent?.invoke()
                        val bottomPad = (imeBottomPx?.value ?: 0).dp
                        Box(Modifier.fillMaxSize().background(Color.Black)) {
                            Text(
                                text = "Edit me smoothly into the composer",
                                style = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                                onTextLayout = { layoutRef = it },
                                modifier = Modifier.align(Alignment.TopEnd).padding(24.dp),
                            )
                            Box(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = bottomPad)
                                    .fillMaxWidth()
                                    .height(72.dp)
                                    .onGloballyPositioned {
                                        editMotionRef?.surfaceAnchor = it
                                        sendMotion.sourceSurface = it
                                        sendMotion.sourceEditor = it
                                    },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return checkNotNull(editMotionRef) to checkNotNull(layoutRef)
    }

    private fun configureComposerDestination(sendMotion: ComposerSendMotion) {
        sendMotion.sourceFill = Color.DarkGray
        sendMotion.sourceBorder = Color.Gray
        sendMotion.sourceTopRadius = 24f
        sendMotion.sourceBottomRadius = 24f
        sendMotion.sourceStrokeWidth = 1f
    }

    private fun sampleEditSource(
        id: String,
        text: String,
        layout: TextLayoutResult,
    ): ComposerEditSource =
        ComposerEditSource(
            messageIdHex = id,
            text = text,
            layout = layout,
            frameBoundsOnScreen = Rect(120f, 120f, 340f, 190f),
            textBoundsOnScreen = Rect(132f, 128f, 328f, 182f),
            fill = Color(0xFF2B6CB0),
            contentColor = Color.White,
            borderColor = Color.Transparent,
            strokeWidthPx = 0f,
            cornerRadiusPx = 16f,
            paragraphDirection = ResolvedTextDirection.Ltr,
        )
}
