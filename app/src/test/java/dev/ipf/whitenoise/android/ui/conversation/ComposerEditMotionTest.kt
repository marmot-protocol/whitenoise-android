package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageBackdrop
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalFocusedMessageBackdrop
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
        composeRule.mainClock.advanceTimeBy(140)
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

    /** Proves the edit flight launches immediately without freezing for IME and fades blur/scrim smoothly. */
    @Test
    fun editFlightStartsImmediatelyWithoutImeFreezeAndReleasesBackdrop() {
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
        val source = sampleEditSource("cc".repeat(32), "Start moving immediately without IME freeze", layout)

        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(editMotion.start(source))
            editMotion.attachHandoffScrim(Color.Black)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(110)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()

        val earlyFrame = checkNotNull(observed.lastOrNull()) { "Flight should draw immediately on launch" }
        assertTrue("Flight must advance immediately without freezing at progress 0", earlyFrame.progress > 0.15f)
        assertTrue("Shared backdrop blur should fade continuously with flight progress", backdrop.presence < 0.9f)
        assertTrue(
            "Handoff scrim should fade continuously with flight progress",
            earlyFrame.scrimAlpha < EDIT_HANDOFF_SCRIM_ALPHA,
        )

        composeRule.mainClock.advanceTimeBy(400)
        composeRule.waitForIdle()
        assertFalse("Flight must clear once animation finishes", editMotion.hidesEditorText)
        assertEquals("Shared backdrop blur must release to zero once flight ends", 0f, backdrop.presence, 0.001f)
        assertNull("Shared backdrop owner must clear once flight ends", backdrop.owner)
    }

    /** Cold IME targets arriving mid-flight must ramp smoothly from zero with no single-frame jump. */
    @Test
    fun lateColdImeTargetBlendsWithoutSingleFrameJump() {
        assertEquals(0f, blendLateEditImeLiftPx(800f, progress = 0.25f, arrivalProgress = 0.25f), 0.001f)
        val halfway = blendLateEditImeLiftPx(800f, progress = 0.625f, arrivalProgress = 0.25f)
        assertTrue("Mid-blend lift should smoothly ramp between 0 and 800 (was $halfway)", halfway in 250f..750f)
        assertEquals(800f, blendLateEditImeLiftPx(800f, progress = 1f, arrivalProgress = 0.25f), 0.001f)
    }

    /** Held keyboard height behind the menu must never be subtracted twice from composer bounds. */
    @Test
    fun heldKeyboardInsetIsNotDoubleCountedInEditProjection() {
        assertEquals(
            "When scaffold already holds full target keyboard height, unapplied lift is zero",
            0f,
            unappliedEditImeLiftPx(imeBottom = 200, imeTargetBottom = 800, navBottom = 60, presentedImeBottom = 800),
            0.001f,
        )
        assertEquals(
            "When target keyboard is taller than held inset, only the unapplied delta is projected",
            200f,
            unappliedEditImeLiftPx(imeBottom = 200, imeTargetBottom = 800, navBottom = 60, presentedImeBottom = 600),
            0.001f,
        )
        assertEquals(
            "With no held inset, live-to-target keyboard lift projects the full remaining delta",
            600f,
            unappliedEditImeLiftPx(imeBottom = 200, imeTargetBottom = 800, navBottom = 60, presentedImeBottom = 0),
            0.001f,
        )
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
        composeRule.mainClock.advanceTimeBy(60)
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

    /** Multi-line reflow cross-dissolve must never drop combined text coverage near zero mid-flight. */
    @Test
    fun multilineReflowCrossfadePreservesMinimumTextCoverage() {
        val (startSrc, startDst) = editTextCrossfadeAlphas(0f)
        assertEquals(1f, startSrc, 0.001f)
        assertEquals(0f, startDst, 0.001f)

        val (endSrc, endDst) = editTextCrossfadeAlphas(1f)
        assertEquals(0f, endSrc, 0.001f)
        assertEquals(1f, endDst, 0.001f)

        for (step in 0..100) {
            val p = step / 100f
            val (src, dst) = editTextCrossfadeAlphas(p)
            assertTrue(
                "Combined text coverage dipped too low at p=$p (src=$src, dst=$dst)",
                src + dst >= 0.45f,
            )
        }
    }

    private fun mountEditMotionHost(
        sendMotion: ComposerSendMotion,
        editingId: MutableState<String?>,
        motionEnabled: MutableState<Boolean>,
        observed: MutableList<ComposerEditFlightGeometry>? = null,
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
                                    .fillMaxWidth()
                                    .height(72.dp)
                                    .onGloballyPositioned {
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
