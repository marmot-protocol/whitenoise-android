package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_OVERLAY_FRAME_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageAction
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageActions
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue

/** Take the callback registered by BubbleFrameHandoff.drawn without letting a timeout simulate a commit. */
internal fun View.takeEditFrameCommit(): Runnable {
    val observer = viewTreeObserver
    val callbacks = observer.javaClass.getDeclaredMethod("captureFrameCommitCallbacks")
    callbacks.isAccessible = true
    val pending = callbacks.invoke(observer) as? List<*> ?: emptyList<Any>()
    assertEquals("The replacement draw must register exactly one commit", 1, pending.size)
    return pending.single() as Runnable
}

/** Two production popup windows and the edit overlay share the same host and a measured message. */
internal class ComposerEditPopupFixture(
    private val rule: ComposeContentTestRule,
    private val readIme: (() -> EditImeMetrics)? = null,
) {
    private val sendMotion = ComposerSendMotion()
    private var editingId by mutableStateOf<String?>(null)
    private var menuOpen by mutableStateOf(true)
    private var dismissals = 0
    private var activations = 0
    private lateinit var activityView: View
    private lateinit var layout: TextLayoutResult
    private lateinit var flight: ComposerEditFlight
    lateinit var motion: ComposerEditMotion
        private set

    // Only the activity overlay needs a controllable renderer. Both Popup windows use their real host.
    private val commitView =
        object : View(ApplicationProvider.getApplicationContext()) {
            /** Request the same frame-commit callback as a hardware activity window. */
            override fun isHardwareAccelerated(): Boolean = true
        }

    /** Tap the command, draw the activity, then try the same tap with the real commit still pending. */
    fun tapEditAndHoldCommit(): Runnable {
        mount()
        val frame = rule.onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG)
        val edit = rule.onNodeWithText("Edit")
        val center = edit.fetchSemanticsNode().boundsInRoot.center - frame.fetchSemanticsNode().boundsInRoot.topLeft
        rule.mainClock.autoAdvance = false
        frame.performTouchInput { click(center) }
        rule.mainClock.advanceTimeBy(32)
        val commit =
            rule.runOnIdle {
                flight = checkNotNull(motion.flight)
                assertTrue(flight.fromPopup)
                assertHostBrightness(expectBubble = true) { 0.12f }
                assertNotNull(motion.lastRenderedGeometry)
                commitView.takeEditFrameCommit()
            }
        frame.performTouchInput { click(center) }
        rule.mainClock.advanceTimeBy(48)
        return commit
    }

    /** The preview is still drawn, but neither a second tap nor accessibility can activate Edit. */
    fun assertWaitingForCommit() {
        rule.onNodeWithText("Edit").assertDoesNotExist()
        assertPopupPicture()
        rule.runOnIdle {
            assertEquals(1, activations)
            assertEquals(0, dismissals)
            assertFalse(flight.preview.isReleased)
            assertEquals(0f, motion.handoffProgress, 0f)
            assertHostBrightness(expectBubble = true) { 0.12f }
        }
    }

    /** After commit, the host owns the only message and its own scrim. */
    fun assertPreviewRetired() {
        rule.onNodeWithText("Edit").assertDoesNotExist()
        assertPopupPicture(expectPreview = false)
        rule.runOnIdle {
            assertTrue(flight.preview.isReleased)
            assertEquals(0, dismissals)
            assertEquals(1, activations)
            assertTrue(motion.hidesEditorText)
            assertHostBrightness(expectBubble = true, tolerance = 2f / 255f) {
                // Three frames after commit, two have elapsed on the 400 ms linear lead.
                val expectedProgress = 0.18f * 32f / 400f
                assertEquals("Two elapsed lead frames", expectedProgress, motion.handoffProgress, 0.002f)
                // The scrim goes from 88% black to clear at 56% of the flight.
                1f - 0.88f * (1f - expectedProgress / 0.56f)
            }
        }
    }

    /** Measured horizontal destination before the keyboard reports its dock. */
    fun composerBounds(): Rect = rule.runOnIdle { checkNotNull(sendMotion.sourceSurface?.screenBounds()) }

    /** A late callback cannot reopen the menu or dismiss it twice. */
    fun assertClosedOnce() {
        rule.onAllNodes(isPopup()).assertCountEquals(0)
        rule.runOnIdle {
            assertEquals(1, dismissals)
            assertEquals(1, activations)
            assertTrue(flight.preview.isReleased)
            assertFalse(motion.hidesEditorText)
            assertHostBrightness(expectBubble = false) { 1f }
        }
    }

    /** Keep the software activity draw and route only the overlay's commit registration to our observer. */
    private fun mount() {
        rule.setContent {
            activityView = LocalView.current
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true, LocalView provides commitView) {
                    ComposerMotionHost(sendMotion, editingId, motionEnabled = true) {
                        motion = checkNotNull(LocalComposerEditMotion.current)
                        motion.waitForImeRise = readIme != null
                        motion.imeMetricsProvider = readIme
                        CompositionLocalProvider(LocalView provides activityView) {
                            Box(Modifier.fillMaxSize().background(Color.White)) {
                                Box(
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .height(64.dp)
                                        .onGloballyPositioned {
                                            sendMotion.sourceSurface = it
                                            sendMotion.sourceEditor = it
                                        },
                                )
                                if (menuOpen) EditMenu()
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    /** Only the message data and edit selection are synthetic. The popup owns dispatch and dismissal. */
    @Composable
    @Suppress("FunctionNaming")
    private fun EditMenu() {
        FocusedMessageActions(
            sourceBounds = IntRect(120, 220, 296, 276),
            touchY = null,
            mine = true,
            actions =
                listOf(
                    FocusedMessageAction(
                        label = "Edit",
                        supportingLabel = null,
                        enabled = true,
                        destructive = false,
                        icon = {},
                        onClick = { error("The measured edit should hand off synchronously") },
                        handoffBeforeDismiss = ::startEdit,
                    ),
                ),
            quickReactions = emptyList(),
            canReact = false,
            selectedReactions = emptySet(),
            previewDescription = "Draft preview",
            previewReady = true,
            preview = {
                Text(
                    "Draft",
                    modifier = Modifier.size(176.dp, 56.dp).background(Color.Magenta).padding(8.dp),
                    onTextLayout = { layout = it },
                )
            },
            onReact = {},
            onMoreReactions = {},
            onDismiss = {
                dismissals++
                menuOpen = false
            },
        )
    }

    /** Use the real measured popup bounds and text for the command's edit source. */
    private fun startEdit(preview: Rect?): Boolean {
        activations++
        val bounds = checkNotNull(preview)
        val source =
            ComposerEditSource(
                messageIdHex = "ee".repeat(32),
                text = "Draft",
                layout = layout,
                frameBoundsOnScreen = bounds,
                textBoundsOnScreen = bounds.deflate(8f),
                fill = Color.Magenta,
                contentColor = Color.White,
                borderColor = Color.Transparent,
                strokeWidthPx = 0f,
                cornerRadiusPx = 8f,
                paragraphDirection = ResolvedTextDirection.Ltr,
            )
        if (!motion.start(source)) return false
        editingId = source.messageIdHex
        return true
    }

    /** Count preview ink in the actual popup roots and reject a second scrim in either window. */
    private fun assertPopupPicture(expectPreview: Boolean = true) {
        val popups = rule.onAllNodes(isPopup(), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(2, popups.size)
        rule.runOnIdle {
            var ink = 0
            for (popup in popups) {
                (popup.root as View).inspectPixels { bitmap ->
                    assertEquals("Only the activity should dim the chat", 0f, Color(bitmap.getPixel(8, 8)).alpha, 0f)
                    ink += bitmap.bubblePixels()
                }
            }
            if (expectPreview) {
                assertTrue("The menu lost its preview before commit", ink > 1_000)
            } else {
                assertEquals("The popup kept a duplicate after commit", 0, ink)
            }
        }
    }

    /** Compare the white transcript's pixels with the single scrim from the same draw. */
    private fun assertHostBrightness(
        expectBubble: Boolean,
        tolerance: Float = 0.02f,
        expected: () -> Float,
    ) {
        activityView.inspectPixels { bitmap ->
            assertEquals(expected(), Color(bitmap.getPixel(8, 8)).red, tolerance)
            assertEquals("Visible replacement in the activity", expectBubble, bitmap.bubblePixels() > 1_000)
        }
    }

    /** Count the magenta fill independently of text, corners and antialiased edges. */
    private fun Bitmap.bubblePixels(): Int {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        return pixels.count {
            android.graphics.Color.red(it) > 240 &&
                android.graphics.Color.blue(it) > 240 &&
                android.graphics.Color.green(it) < 16
        }
    }

    /** Rasterize one window alone so a duplicate in the activity cannot mask a missing popup picture. */
    private fun View.inspectPixels(inspect: (Bitmap) -> Unit) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            draw(Canvas(bitmap))
            inspect(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}
