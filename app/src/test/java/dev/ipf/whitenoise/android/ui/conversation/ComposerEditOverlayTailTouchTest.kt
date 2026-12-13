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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The edit overlay stops taking taps once its scrim has faded, even while a slow keyboard keeps the flight alive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerEditOverlayTailTouchTest {
    @get:Rule val composeRule = createComposeRule()

    /** A tap in the settle tail after the scrim fades reaches the transcript underneath the still-drawing overlay. */
    @Test
    fun tapAfterScrimFadesReachesTranscriptDuringSlowKeyboardTail() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val imeBottom = mutableIntStateOf(0)
        val imeTarget = mutableIntStateOf(0)
        var underlyingClicks = 0
        val (motion, layout) = mountTranscriptHost(sendMotion, editingId, imeBottom) { underlyingClicks++ }
        motion.imeMetricsProvider = {
            EditImeMetrics(imeBottom.intValue, imeTarget.intValue, navBottomPx = 0, presentedImeBottomPx = 0)
        }
        sendMotion.sourceFill = Color.DarkGray
        sendMotion.sourceBorder = Color.Gray
        sendMotion.sourceTopRadius = 24f
        sendMotion.sourceBottomRadius = 24f
        val source = editSource(layout)

        composeRule.runOnIdle {
            editingId.value = source.messageIdHex
            assertTrue(motion.start(source))
            motion.attachHandoffScrim(Color.Black)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle {
            imeTarget.intValue = 220
            imeBottom.intValue = 110
            Snapshot.sendApplyNotifications()
        }
        // The main flight completes and the scrim has faded while the stalled keyboard holds the settle tail open.
        composeRule.mainClock.advanceTimeBy(EDIT_IME_SYNC_FLIGHT_MILLIS + 32L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(COMPOSER_EDIT_OVERLAY_TAG).assertExists()

        composeRule.onRoot().performTouchInput { click(center) }
        composeRule.waitForIdle()
        assertEquals("A tap after the scrim fades must reach the transcript", 1, underlyingClicks)
    }

    /** Mounts the motion host over a clickable dark transcript with a composer above the keyboard inset. */
    private fun mountTranscriptHost(
        sendMotion: ComposerSendMotion,
        editingId: MutableState<String?>,
        imeBottom: MutableIntState,
        onTranscriptClick: () -> Unit,
    ): Pair<ComposerEditMotion, TextLayoutResult> {
        var editMotion: ComposerEditMotion? = null
        var layout: TextLayoutResult? = null
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    ComposerMotionHost(sendMotion, editingId.value, true) {
                        editMotion = LocalComposerEditMotion.current
                        Box(Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onTranscriptClick)) {
                            Text(
                                text = "Edit me smoothly into the composer",
                                style = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                                onTextLayout = { layout = it },
                                modifier = Modifier.align(Alignment.TopEnd).padding(24.dp),
                            )
                            Box(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = imeBottom.intValue.dp)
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
        return checkNotNull(editMotion) to checkNotNull(layout)
    }

    private fun editSource(layout: TextLayoutResult): ComposerEditSource =
        ComposerEditSource(
            messageIdHex = "33".repeat(32),
            text = "Tap through the faded scrim",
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
