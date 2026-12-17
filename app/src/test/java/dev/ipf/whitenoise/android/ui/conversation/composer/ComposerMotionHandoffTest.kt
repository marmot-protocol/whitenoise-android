package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingSession
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.accountActionColors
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

    /** Checks that locking eases the timer back from its last visible position. */
    @Test fun diagonalLockSettlesFromTheLastDrawnDrag() = checkRelease(motion = true)

    /** Checks that the timer follows the finger and recenters on the first locked frame. */
    @Test fun reducedMotionStillTracksTheHoldAndLocksImmediately() = checkRelease(motion = false)

    /** Checks that discarding holds the timer at its last visible drag offset through the exit. */
    @Test fun cancellationSlidesOutWithoutRecenteringTheTimer() = checkRelease(motion = true, discard = true)

    /** Crosses the gesture threshold between draws to expose a jump when the controller resets its offsets. */
    private fun checkRelease(
        motion: Boolean,
        discard: Boolean = false,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = syntheticRecorder(scope)
        var drawn = 0f
        val hint = RecordingHintOpacity()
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
                assertEquals(-4.5f, drawn, 0f)
                val beforeRelease = hint.read(controller)
                assertTrue(beforeRelease > 0f && beforeRelease < 1f)
                // The event crossing the threshold resets both axes before the next frame.
                if (discard) {
                    controller.updateDrag(-126f, -70f, 120f, 80f)
                    controller.cancel()
                } else {
                    controller.updateDrag(-108f, -85f, 120f, 80f)
                    controller.lock()
                }
                assertEquals(0f, controller.hold.dragOffsetPx, 0f)
                assertEquals(if (discard) beforeRelease else 0f, hint.read(controller), 0f)
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { assertEquals(if (motion) -4.5f else 0f, drawn, 0f) }
            rule.mainClock.advanceTimeBy(80L)
            rule.runOnIdle {
                if (motion && !discard) assertTrue("expected a partial settle, got $drawn", drawn > -4.5f && drawn < 0f)
            }
            rule.mainClock.advanceTimeBy(APP_MOTION_CLOSE_MILLIS.toLong())
            rule.runOnIdle { assertEquals(if (discard) -4.5f else 0f, drawn, 0f) }
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    /** Delete replaces the hold glyph on the first locked frame, while the timer keeps its initial position. */
    @Test fun diagonalLockShowsOnlyTheActionableTrashWhileTheTimerSettles() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = syntheticRecorder(scope)
        rule.mainClock.autoAdvance = false
        try {
            assertTrue(controller.start())
            controller.updateDrag(-90f, -70f, 120f, 80f)
            rule.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            voiceRecordingController = controller,
                        )
                    }
                }
            }
            rule.mainClock.advanceTimeBy(320L)
            val decoration = rule.onNodeWithTag("composer.voice.trash", useUnmergedTree = true)
            val delete = rule.onNodeWithContentDescription(context.getString(R.string.voice_message_cancel))
            val timer = rule.onNodeWithText("0:", substring = true, useUnmergedTree = true)
            decoration.assertIsDisplayed()
            delete.assertDoesNotExist()
            val held = timer.fetchSemanticsNode().boundsInRoot.left
            rule.runOnIdle {
                controller.lock()
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            delete.assertIsDisplayed()
            decoration.assertDoesNotExist()
            val first = timer.fetchSemanticsNode().boundsInRoot.left
            rule.mainClock.advanceTimeBy(64L)
            val moving = timer.fetchSemanticsNode().boundsInRoot.left
            rule.mainClock.advanceTimeBy(APP_MOTION_CLOSE_MILLIS.toLong())
            val settled = timer.fetchSemanticsNode().boundsInRoot.left
            assertEquals(held, first, 1f)
            assertTrue("timer positions $first, $moving, $settled", first > moving && moving > settled)
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    /** Both cancel directions retain the whole status row without changing the physical swipe threshold. */
    @Test fun cancelTravelStaysInsideTheStripPadding() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = syntheticRecorder(scope)
        var drawn = 0f
        try {
            assertTrue(controller.start())
            rule.setContent {
                val read = rememberStripTranslation(controller)
                Box(Modifier.fillMaxSize().graphicsLayer { drawn = read() })
            }
            for (direction in listOf(-1f, 1f)) {
                rule.runOnIdle { controller.hold.aimCancel(direction) }
                for (distance in listOf(0f, 60f, 120f, 150f, 60f, 0f)) {
                    rule.runOnIdle { controller.updateDrag(direction * distance, 0f, 120f, 80f) }
                    rule.runOnIdle {
                        assertEquals(direction * distance.coerceAtMost(120f) / 20f, drawn, 0.001f)
                        assertEquals(distance > 120f, controller.hold.willCancel)
                    }
                }
            }
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    /** Inspect the strip, toolbar and external launcher at the same clock tick through entry and discard. */
    @Test fun startingAndDiscardingNeverSuperimposeVoiceAndIdleControls() = checkVoiceHandoff(motion = true)

    /** Start and discard replace the controls in a single frame when motion is disabled. */
    @Test fun reducedMotionVoiceControlsSwitchImmediately() = checkVoiceHandoff(motion = false)

    /** Green marks the waveform slot and red the toolbar, both outside the actual strip's bounds. */
    private fun checkVoiceHandoff(motion: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = syntheticRecorder(scope)
        val animations = mutableStateOf(motion)
        var shielded = false
        rule.mainClock.autoAdvance = false
        try {
            rule.setContent {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides animations.value) {
                    val slot =
                        rememberVoiceRecordingSlot(
                            controller,
                            voiceComposerPhase(controller, null),
                            48.dp,
                            ComposerActionRowAlignment(Alignment.End) { 0f },
                            expandedControlLayout = false,
                        )
                    shielded = slot != null
                    Box(Modifier.size(320.dp, 48.dp).background(Color.Black).testTag("voice")) {
                        slot?.content?.invoke(this)
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .size(12.dp)
                                .graphicsLayer { alpha = slot?.inputAlpha?.value ?: 1f }
                                .background(Color.Red),
                        )
                        Box(Modifier.align(Alignment.BottomEnd)) {
                            VoiceLauncher(slot) {
                                Box(Modifier.size(12.dp).background(Color.Green).testTag("launcher"))
                            }
                        }
                    }
                }
            }
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle {
                assertTrue(controller.start())
                Snapshot.sendApplyNotifications()
            }
            checkVoiceFrames(motion, entering = true)
            rule.runOnIdle {
                controller.lock()
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeBy(320L)
            rule.runOnIdle {
                controller.cancel()
                Snapshot.sendApplyNotifications()
            }
            checkVoiceFrames(motion, entering = false)
            assertRetiredStrip(animations) { shielded }
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    /** Changing the system preference must never reinstall the strip over the live toolbar. */
    private fun assertRetiredStrip(
        animations: MutableState<Boolean>,
        shielded: () -> Boolean,
    ) {
        for (enabled in listOf(false, true)) {
            rule.runOnIdle {
                animations.value = enabled
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { assertTrue("retired strip shield returned", !shielded()) }
        }
    }

    /** Keep Stop lit on entry. On discard, remove Pause before the normal waveform returns. */
    private fun checkVoiceFrames(
        motion: Boolean,
        entering: Boolean,
    ) {
        var sawStrip = false
        var sawFade = false
        val frameCount = if (motion) 21 else 1
        repeat(frameCount) { frame ->
            rule.mainClock.advanceTimeByFrame()
            val pixels = rule.onNodeWithTag("voice").captureToImage().toPixelMap()
            val strip = (0 until 260).any { pixels[it, 24].red > 0f }
            val toolbar = pixels[314, 6].red
            val launcher = pixels[314, 42].green
            if (strip) {
                sawStrip = true
                assertEquals("toolbar overlap at frame $frame", 0f, toolbar, 0f)
                if (!entering) rule.onNodeWithTag("launcher").assertDoesNotExist()
            }
            if (entering) assertEquals(1f, launcher, 0f)
            if (toolbar in 0.01f..0.99f) sawFade = true
            if (!entering && launcher > 0f) assertEquals(toolbar, launcher, 0.01f)
            if (frame == frameCount - 1) {
                assertEquals(entering, strip)
                assertEquals(if (entering) 0f else 1f, toolbar, 0f)
                assertEquals(1f, launcher, 0f)
            }
        }
        assertEquals(motion || entering, sawStrip)
        assertEquals(motion, sawFade)
    }

    /** A recovered take replaces the emoji, clipboard and Message hint without painting over them. */
    @Test fun recoveredVoiceReviewWaitsForIdleControlsToClear() = checkRecoveredVoiceReview(motion = true)

    /** A restored review replaces the editor on its first frame when motion is disabled. */
    @Test fun reducedMotionVoiceReviewReplacesTheEditorImmediately() = checkRecoveredVoiceReview(motion = false)

    /** Mark the incoming slot at the far end so the real controls and hint stay visible to pixel checks. */
    private fun checkRecoveredVoiceReview(motion: Boolean) {
        val restored = mutableStateOf(false)
        val review: @Composable (Dp) -> Unit = {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.size(24.dp).background(Color.Red))
            }
        }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                    ComposerPill(
                        textFieldValue = TextFieldValue(),
                        composerFocus = remember { FocusRequester() },
                        emojiPickerOpen = false,
                        onValueChange = {},
                        onEmojiPickerToggle = {},
                        onAttachmentsToggle = {},
                        attachmentSheetOpen = false,
                        onPickFromGallery = null,
                        onPickDocument = null,
                        actionColors = accountActionColors(appState = null),
                        inputContentVisible = !restored.value,
                        inputFocusEnabled = !restored.value,
                        voiceReviewContent = if (restored.value) review else null,
                        modifier = Modifier.testTag("recovery-pill"),
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(320L)
        val pill = rule.onNodeWithTag("recovery-pill", useUnmergedTree = true)
        val idle = pill.captureToImage().toPixelMap()
        assertTrue("missing shortcuts", idle.hasInputPixels(16 until 80))
        assertTrue("missing hint", idle.hasInputPixels(104 until 180))
        rule.runOnIdle {
            restored.value = true
            Snapshot.sendApplyNotifications()
        }
        var sawFade = false
        val frameCount = if (motion) 21 else 1
        repeat(frameCount) { frame ->
            rule.mainClock.advanceTimeByFrame()
            val pixels = pill.captureToImage().toPixelMap()
            val alpha = pixels[pixels.width - 12, pixels.height / 2].red
            if (alpha > 0f) assertTrue("input behind review at frame $frame", !pixels.hasInputPixels(16 until 220))
            if (alpha in 0.01f..0.99f) sawFade = true
            if (frame == frameCount - 1) assertEquals(1f, alpha, 0f)
        }
        assertEquals(motion, sawFade)
    }

    /** Inside the AMOLED border only the ordinary shortcuts and hint contribute green. */
    private fun PixelMap.hasInputPixels(columns: IntRange): Boolean =
        (8 until height - 8).any { row ->
            columns.any { column -> this[column, row].green > 0f }
        }

    /** Runs the recording controller synchronously so only the test clock advances the animation. */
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
                    /** Enters the held state without waiting for microphone startup. */
                    override fun start() = Unit

                    /** Returns no recording because the session captures no samples. */
                    override fun stop() = null

                    /** Leaves the controller to reset the drag without any audio cleanup. */
                    override fun cancel() = Unit
                }
            },
            mainDispatcher = Dispatchers.Unconfined,
            recorderDispatcher = Dispatchers.Unconfined,
        )

    /** Repeated reveals must leave the grid at its final measured height. */
    @Test fun pickerMeasuresTheGridAtRestWhileRevealingTheViewport() {
        val heights = mutableListOf<Int>()
        val visible = mutableStateOf(1.dp)
        var exposed = 0
        rule.setContent {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .onSizeChanged { exposed = it.height }
                        .emojiRevealViewport(320.dp) { visible.value }
                        .onSizeChanged { heights += it.height }
                        .fillMaxSize(),
                )
            }
        }
        for (height in listOf(1, 18, 123, 320, 95)) {
            rule.runOnIdle { visible.value = height.dp }
            rule.runOnIdle { assertEquals(height, exposed) }
        }
        assertEquals(listOf(320), heights)
    }

    /** A small red result over the green grid lets each layer be measured independently against black. */
    private fun renderSearchLayers(
        initiallyOpen: Boolean,
        motionEnabled: Boolean = true,
    ): MutableState<Boolean> {
        val open = mutableStateOf(initiallyOpen)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ComposerSearchOverlay(
                searchOpen = open.value,
                motionEnabled = motionEnabled,
                modifier = Modifier.fillMaxSize().background(Color.Black),
                search = {
                    val tint = if (open.value) Color.Red else Color.Blue
                    Box(Modifier.size(64.dp).background(tint).testTag("results"))
                },
            ) { browse -> Box(browse.fillMaxSize().background(Color.Green)) }
        }
        rule.mainClock.advanceTimeByFrame()
        return open
    }

    /** Recents already have cells on the first, transparent frame. Only the field can take input then. */
    @Test fun resultTapsWaitForTheFirstVisibleSearchFrame() {
        var picks = 0
        val open = mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ComposerSearchOverlay(
                open.value,
                true,
                Modifier.size(64.dp).testTag("searchArea"),
                search = { visible -> Box(Modifier.size(64.dp).clickable(enabled = visible) { picks++ }) },
            ) { browse -> Box(browse.size(64.dp)) }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            open.value = true
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(32L)
        rule.onNodeWithTag("searchArea").performTouchInput { click() }
        rule.runOnIdle { assertEquals(0, picks) }
        rule.mainClock.advanceTimeBy(COMPOSER_EMOJI_PANE_MOTION_MILLIS + 100L)
        rule.onNodeWithTag("searchArea").performTouchInput { click() }
        rule.runOnIdle { assertEquals(1, picks) }
    }

    /** A tap on the category bar cannot delete a draft while the previous results are still visible. */
    @Test fun browseInputWaitsForVisibleControlsAfterSearch() {
        var deletions = 0
        val open = mutableStateOf(true)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ComposerSearchOverlay(open.value, true, Modifier.size(64.dp).testTag("gridArea"), search = {}) { modifier ->
                Box(modifier.size(64.dp).clickable { deletions++ }.testTag("backspace"))
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            open.value = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(48L)
        rule.onNodeWithTag("gridArea").performTouchInput { click() }
        rule.runOnIdle { assertEquals(0, deletions) }
        rule.mainClock.advanceTimeBy(COMPOSER_EMOJI_PANE_MOTION_MILLIS + 100L)
        rule.onNodeWithTag("backspace").performTouchInput { click() }
        rule.runOnIdle { assertEquals(1, deletions) }
    }

    /** Uses distinct colors to catch a redraw of the search results after their controls disappear. */
    @Test fun searchFadesItsPreviousPixelsWithoutKeepingLiveContent() {
        val open = renderSearchLayers(initiallyOpen = true)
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
        assertEquals("the browse heading must wait for the old results", 0f, fading.green, 0f)
        assertEquals(0f, fading.blue, 0f)
        rule.runOnIdle {
            open.value = true
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(COMPOSER_EMOJI_PANE_MOTION_MILLIS + 100L)
        rule.onNodeWithTag("results").assertIsDisplayed()
        assertEquals(Color.Red, rule.onRoot().captureToImage().toPixelMap()[20, 20])
    }

    /** Check every frame in both directions, including the first heading behind the outgoing results. */
    @Test fun searchAndGridNeverDrawOverEachOther() {
        val open = renderSearchLayers(initiallyOpen = false)
        for (opening in listOf(true, false)) {
            rule.runOnIdle {
                open.value = opening
                Snapshot.sendApplyNotifications()
            }
            var previous = if (opening) -1f else 1f
            var gridFaded = false
            var resultsFaded = false
            repeat(22) { frame ->
                rule.mainClock.advanceTimeByFrame()
                val position = searchPosition()
                assertTrue(
                    "opening=$opening frame=$frame moved from $previous to $position",
                    if (opening) position >= previous else position <= previous,
                )
                assertEquals("discontinuous fade at frame $frame", previous, position, 0.30f)
                if (position in -0.99f..-0.01f) gridFaded = true
                if (position in 0.01f..0.99f) resultsFaded = true
                previous = position
            }
            assertTrue("expected both fades when opening=$opening", gridFaded && resultsFaded)
            assertEquals(if (opening) 1f else -1f, previous, 0f)
        }
    }

    /** Reverse twice before either fade finishes and check that the visible layer follows each turn. */
    @Test fun reversingSearchResumesFromTheVisibleLayer() {
        val open = renderSearchLayers(initiallyOpen = false)
        for (opening in listOf(true, false, true)) {
            val before = searchPosition()
            rule.runOnIdle {
                open.value = opening
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            // The previous tween can advance one more 16 ms tick before the target changes.
            assertEquals("reversal jumped", before, searchPosition(), 0.30f)
            rule.mainClock.advanceTimeBy(64L)
            val early = searchPosition()
            rule.mainClock.advanceTimeBy(64L)
            val late = searchPosition()
            assertTrue("interrupted fade must still be moving", late > -1f && late < 1f)
            assertTrue("opening=$opening moved from $early to $late", if (opening) late > early else late < early)
        }
        rule.mainClock.advanceTimeBy(COMPOSER_EMOJI_PANE_MOTION_MILLIS.toLong())
        assertEquals(1f, searchPosition(), 0f)
    }

    /** The covered and exposed green grid pixels must agree. Red marks search and blue a stale redraw. */
    private fun searchPosition(): Float {
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        val shared = pixels[20, 20]
        val browse = pixels[20, 120].green
        assertEquals("search content redrawn after close", 0f, shared.blue, 0f)
        assertEquals("grid obscured by search", browse, shared.green, 0.01f)
        assertEquals("search and grid both visible", 0f, minOf(shared.red, browse), 0f)
        return shared.red - browse
    }

    /** The reduced-motion path releases search immediately and shows the full grid on the next draw. */
    @Test fun reducedMotionClosesSearchInOneFrame() {
        val open = renderSearchLayers(initiallyOpen = true, motionEnabled = false)
        assertEquals(1f, searchPosition(), 0f)
        rule.runOnIdle {
            open.value = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("results").assertDoesNotExist()
        assertEquals(-1f, searchPosition(), 0f)
    }

    /** Tries both a saved accessibility action and a tap at the former backspace position during dismissal. */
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
