package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingSession
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Covers the first frame after a gesture reset and the last frames of the closing picker. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerMotionHandoffTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun diagonalLockSettlesFromTheLastDrawnDrag() = checkRelease(motion = true)

    @Test fun reducedMotionStillTracksTheHoldAndLocksImmediately() = checkRelease(motion = false)

    @Test fun cancellationSlidesOutWithoutRecenteringTheTimer() = checkRelease(motion = true, discard = true)

    private fun checkRelease(
        motion: Boolean,
        discard: Boolean = false,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = syntheticRecorder(scope)
        var drawn = 0f
        rule.mainClock.autoAdvance = false
        try {
            assertTrue(controller.start())
            controller.updateDrag(-90f, -70f, 120f, 80f)
            rule.setContent {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                    val read = rememberStripTranslation(controller)
                    Box(Modifier.fillMaxSize().graphicsLayer { drawn = read() })
                }
            }
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle {
                assertEquals(-90f, drawn, 0f)
                // The event crossing the threshold resets both axes before the next frame.
                if (discard) {
                    controller.updateDrag(-126f, -70f, 120f, 80f)
                    controller.cancel()
                } else {
                    controller.updateDrag(-108f, -85f, 120f, 80f)
                    controller.lock()
                }
                assertEquals(0f, controller.hold.dragOffsetPx, 0f)
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { assertEquals(if (motion) -90f else 0f, drawn, 0f) }
            rule.mainClock.advanceTimeBy(80L)
            rule.runOnIdle {
                if (motion && !discard) assertTrue("expected a partial settle, got $drawn", drawn > -90f && drawn < 0f)
            }
            rule.mainClock.advanceTimeBy(APP_MOTION_CLOSE_MILLIS.toLong())
            rule.runOnIdle { assertEquals(if (discard) -90f else 0f, drawn, 0f) }
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    private fun syntheticRecorder(scope: CoroutineScope) =
        VoiceRecordingController(
            context = context,
            outputDirectory = context.cacheDir,
            scope = scope,
            onPermissionRequest = { true },
            onRecordingComplete = { _, _ -> },
            onError = { throw it },
            recorderFactory = { _, _, _ ->
                object : VoiceRecordingSession {
                    override fun start() = Unit

                    override fun stop() = null

                    override fun cancel() = Unit
                }
            },
            mainDispatcher = Dispatchers.Unconfined,
            recorderDispatcher = Dispatchers.Unconfined,
        )

    @Test fun searchFadesItsPreviousPixelsWithoutKeepingLiveContent() {
        val open = mutableStateOf(true)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Crossfade(open.value, animationSpec = tween(COMPOSER_EMOJI_PANE_MOTION_MILLIS)) { search ->
                    if (search) {
                        EmojiSearchFrame(active = open.value, motionEnabled = true) {
                            val tint = if (open.value) Color.Red else Color.Blue
                            Box(Modifier.fillMaxSize().background(tint).testTag("results"))
                        }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("results").assertIsDisplayed()
        assertEquals(Color.Red, rule.onRoot().captureToImage().toPixelMap()[20, 20])
        rule.runOnIdle {
            open.value = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(96L)
        rule.onNodeWithTag("results").assertDoesNotExist()
        val fading = rule.onRoot().captureToImage().toPixelMap()[20, 20]
        assertTrue("render the old matches through the fade", fading.red > 0f && fading.red < 1f)
        assertEquals(0f, fading.blue, 0f)
        rule.runOnIdle {
            open.value = true
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(COMPOSER_EMOJI_PANE_MOTION_MILLIS + 100L)
        rule.onNodeWithTag("results").assertIsDisplayed()
        assertEquals(Color.Red, rule.onRoot().captureToImage().toPixelMap()[20, 20])
    }

    @Test fun closingPaneDropsItsActionsEvenThoughItStillOccupiesSpace() {
        val requested = mutableStateOf(true)
        var deletes = 0
        rule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { 320.dp },
                    recentEmojis = emptyList(),
                    onEmojiUsed = {},
                    onEmojiPicked = {},
                    onBackspace = { deletes++ },
                    onSearchActiveChange = {},
                    acceptsInput = { requested.value },
                )
            }
        }
        val key = rule.onNodeWithContentDescription(context.getString(R.string.emoji_backspace))
        val node = key.assertIsDisplayed().fetchSemanticsNode()
        val lateClick = checkNotNull(node.config[SemanticsActions.OnClick].action)
        val center = node.boundsInRoot.center
        rule.runOnIdle {
            requested.value = false
            lateClick()
        }
        key.assertDoesNotExist()
        rule.onRoot().performTouchInput { click(center) }
        rule.runOnIdle {
            assertEquals(0, deletes)
            requested.value = true
        }
        key.performClick()
        rule.runOnIdle { assertEquals(1, deletes) }
    }
}
