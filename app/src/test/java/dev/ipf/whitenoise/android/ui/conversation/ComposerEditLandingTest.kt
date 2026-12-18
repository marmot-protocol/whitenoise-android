package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDITOR_VIEWPORT_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDIT_CANCEL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_HANDLE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerEditFocusEffect
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Covers the change from an empty inline editor to an edit above the action row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerEditLandingTest {
    @get:Rule val rule = createComposeRule()
    private val send = ComposerSendMotion()
    private val draft = ComposerTextState(TextFieldValue(""))
    private val focus = FocusRequester()
    private val editingId = mutableStateOf<String?>(null)
    private val frames = mutableListOf<ComposerEditFlightGeometry>()
    private lateinit var motion: ComposerEditMotion
    private lateinit var measurer: TextMeasurer

    /** A short window keeps Send inline, so the editor can be narrower than the lifted message. */
    @Test
    fun compactEditorKeepsBothEndsOfTheVisibleLineUntilRewrap() {
        verifyCompactEditor("A\nKeep every letter on screen", rtl = false)
    }

    /** The leading edge stays fixed on the right when the editor narrows. */
    @Test
    fun compactEditorKeepsRightAlignedTextInsideTheClip() {
        verifyCompactEditor("س\nهذا نص طويل يمتد عبر السطر", rtl = true)
    }

    /** Replay the narrowing viewport with the editor absent, unchanged and wrapped onto more lines. */
    private fun verifyCompactEditor(
        text: String,
        rtl: Boolean,
    ) {
        val direction = if (rtl) TextDirection.Rtl else TextDirection.Ltr
        val source = mountEmptyComposer(text, direction = direction)
        assertEquals(rtl, source.paragraphDirection == ResolvedTextDirection.Rtl)
        val bubble = source.frameBoundsOnScreen
        val pill = bubble.inflate(8f)
        val editor = Rect(pill.left + 12f, pill.top, pill.center.x, pill.bottom)
        val width = Constraints(maxWidth = editor.width.toInt())
        val destination = measurer.measure(text, style = source.layout.layoutInput.style, constraints = width)
        assertTrue(destination.lineCount > source.layout.lineCount)
        val cache = EditDestinationCache()
        val extent = if (rtl) source.layout.size.width - source.layout.getLineLeft(1) else source.layout.getLineRight(1)
        for (layout in listOf(null, source.layout, destination)) {
            val start = cache.reflowStart(source, layout, editor, editor, shrinking = false)
            assertEquals(layout === destination, start != null)
            for (frame in 0..99) {
                val p = frame / 100f
                val bounds = editFlightBounds(bubble, pill, p, p)
                val clip = editTextViewport(bounds, pill, editor, p, start == null)
                val x = editTextAnchorX(bubble, source.textBoundsOnScreen, pill, editor, bounds, rtl, p)
                val rewrapped = useEditorWrapping(start == null, p, start ?: 1f)
                val visible = if (rewrapped) destination else source.layout
                val scale = cache.lineScale(visible, clip, x, rtl)
                val space = if (rtl) x - clip.left else clip.right - x
                val expected = if (rewrapped) 1f else minOf(1f, space / extent)
                assertEquals("Frame $frame, rtl=$rtl", expected, scale, 0.001f)
            }
        }
    }

    /** Same line breaks can hide an alignment change from the popup to the full-width editor. */
    @Test
    fun arabicLineMovesToItsMeasuredPositionBeforeTheEditorTakesOver() {
        val text = "موعدنا غدًا"
        val source = mountEmptyComposer(text, direction = TextDirection.Ltr)
        val bubble = source.frameBoundsOnScreen
        val pill = Rect(8f, 500f, 352f, 580f)
        val editor = pill.deflate(12f)
        val destination =
            measurer.measure(
                text,
                style =
                    source.layout.layoutInput.style
                        .copy(textDirection = TextDirection.ContentOrLtr),
                constraints = Constraints.fixedWidth(editor.width.toInt()),
            )
        assertTrue(sameLineWrapping(source.layout, destination))
        assertTrue(destination.getLineLeft(0) > editor.width / 2f)
        val first = source.textBoundsOnScreen.left + source.layout.getLineLeft(0)
        val last = editor.left + destination.getLineLeft(0)
        for (frame in 0..100) {
            val p = frame / 100f
            val bounds = editFlightBounds(bubble, pill, p, p)
            val origin = source.editTextOrigin(pill, editor, bounds, p, p, destination)
            val ink = origin.x + source.layout.getLineLeft(0)
            assertEquals("Frame $frame", first + (last - first) * p, ink, 0.01f)
        }
    }

    /** A cached compact inset would move the text sideways as soon as the real editor starts drawing. */
    @Test
    fun lastOverlayTextAndClipMatchFirstLiveFrameAfterEmptyComposerExpands() {
        verifyLanding("Short edit")
    }

    /** The first focused frame may scroll to the last line before the inline field expands. */
    @Test
    fun multilineEditKeepsEveryLineAboveTheToolbarThroughHandoff() {
        verifyLanding("Keep the top line\nand the middle line\nand the last line.")
    }

    /** No overlay hides a stale compact row when reduced motion skips the edit flight. */
    @Test
    fun reducedMotionShowsTheWholePrefillAboveCancelOnTheFirstFrame() {
        val source = mountEmptyComposer("First line\nSecond line\nLast line", motionEnabled = false)
        rule.mainClock.autoAdvance = false
        rule.publishEditMotionState {
            assertFalse(motion.start(source))
            editingId.value = source.messageIdHex
            draft.beginEdit(source.messageIdHex, source.text)
            draft.focusRequestedForEdit = focus.requestFocus()
        }

        rule.mainClock.advanceTimeByFrame()
        rule.onRoot().captureToImage()
        val editor = rule.onNodeWithTag(COMPOSER_EDITOR_VIEWPORT_TAG).fetchSemanticsNode().boundsInRoot
        val cancel = rule.onNodeWithTag(COMPOSER_EDIT_CANCEL_TAG).fetchSemanticsNode().boundsInRoot
        rule.runOnIdle {
            val layout = checkNotNull(send.sourceLayout)
            assertEquals(source.text, layout.layoutInput.text.text)
            assertTrue("Every line fits in the editor", editor.height + 1f >= layout.size.height)
            assertTrue("The chip must not cover the last line", editor.bottom <= cancel.top)
        }
    }

    /** Prefilled edit mode requests focus and shows the keyboard during its first composition without a frame delay. */
    @Test
    fun composerEditFocusRequestsFocusAndKeyboardInFirstComposition() {
        var focusBeforeEffect = false
        var showsBeforeEffect = -1
        val keyboard = RecordingKeyboardController()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> },
                    onPickFromGallery = {},
                    editingMessageId = editingId.value,
                    editingInitialText = editingId.value?.let { "Edited body" },
                    composerFocus = focus,
                    softwareKeyboardController = keyboard,
                    textState = draft,
                    onBottomInputChanged = {
                        focusBeforeEffect = draft.focusRequestedForEdit
                        showsBeforeEffect = keyboard.showCalls
                    },
                )
            }
        }
        rule.waitForIdle()
        rule.publishEditMotionState {
            editingId.value = "ee".repeat(32)
            draft.beginEdit("ee".repeat(32), "Edited body")
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag(COMPOSER_EDITOR_VIEWPORT_TAG).assertIsFocused()
        assertTrue("SideEffect must request focus before LaunchedEffect runs", focusBeforeEffect)
        assertEquals("SideEffect must show the keyboard before LaunchedEffect runs", 1, showsBeforeEffect)
        assertEquals("LaunchedEffect must not call show a second time", 1, keyboard.showCalls)
    }

    /** A failed initial focus request does not keep retrying focus or keyboard show on later recompositions. */
    @Test
    fun failedInitialEditFocusDoesNotRetryOnLaterRecompositions() {
        val keyboard = RecordingKeyboardController()
        val attachField = mutableStateOf(false)
        rule.setContent {
            ComposerEditFocusEffect(
                textState = draft,
                editingMessageId = editingId.value,
                editingInitialText = editingId.value?.let { "Edited body" },
                composerFocus = focus,
                softwareKeyboardController = keyboard,
                onBottomInputChanged = {},
            )
            if (attachField.value) {
                Box(Modifier.focusRequester(focus).focusable())
            }
        }
        rule.runOnIdle {
            editingId.value = "ee".repeat(32)
            draft.beginEdit("ee".repeat(32), "Edited body")
        }
        rule.waitForIdle()
        assertFalse("Unattached FocusRequester cannot acquire focus", draft.focusRequestedForEdit)
        assertEquals("Failed SideEffect focus must not show the keyboard", 0, keyboard.showCalls)
        // Attaching the field on a later recomposition must not trigger another edit-start focus attempt.
        rule.runOnIdle { attachField.value = true }
        rule.waitForIdle()
        assertFalse("Subsequent recompositions must not retry focus", draft.focusRequestedForEdit)
        assertEquals("Subsequent recompositions must not retry keyboard show", 0, keyboard.showCalls)
    }

    /** Check the last moving frames as well as the first native frame and the settled editor. */
    private fun verifyLanding(text: String) {
        val source = mountEmptyComposer(text)
        val compact = rule.runOnIdle { checkNotNull(motion.editorViewport?.screenBounds()) }
        rule.mainClock.autoAdvance = false
        rule.publishEditMotionState {
            motion.waitForImeRise = false
            assertTrue(motion.start(source))
            editingId.value = source.messageIdHex
            draft.beginEdit(source.messageIdHex, source.text)
        }

        drawThroughHandoff()
        rule.onNodeWithTag(COMPOSER_EDITOR_VIEWPORT_TAG).assertIsFocused()
        val sampled = frames.any { it.progress > 0f && it.progress < EDIT_COMPOSER_REVEAL_START }
        assertTrue("Sample the hidden composer before it reveals", sampled)
        val revealed = frames.filter { it.progress >= EDIT_COMPOSER_REVEAL_START && it.progress < 1f }
        assertTrue("Sample the visible moving editor", revealed.isNotEmpty())
        revealed.forEach {
            val inset = it.textTarget.top - it.bounds.top
            assertTrue("Text scrolled out of its pill by ${-inset}px at ${it.progress}", inset >= 0f)
        }
        val landing = frames.last()
        assertEquals("The overlay must draw its destination", 1f, landing.progress, 0.001f)
        rule.runOnIdle {
            val expanded = checkNotNull(motion.editorViewport?.screenBounds())
            val widened = expanded.left < compact.left && expanded.width > compact.width
            assertTrue("The field must leave its inline slot", widened)
            assertLiveEditorMatches(landing, source.text)
        }
        // A still-running inner row animation could otherwise move the live editor after handoff.
        rule.mainClock.advanceTimeBy(320)
        rule.runOnIdle { assertLiveEditorMatches(landing, source.text) }
    }

    /** Drive every draw, including the hidden frames that supply the cached editor and clip offsets. */
    private fun drawThroughHandoff() {
        repeat(24) {
            rule.mainClock.advanceTimeByFrame()
            rule.onRoot().captureToImage()
            if (rule.runOnIdle { motion.flight == null }) return
            if (motion.composerSurfaceAlpha > 0f) {
                val handle = rule.onNodeWithTag(COMPOSER_RESIZE_HANDLE_TAG).fetchSemanticsNode().boundsInRoot
                val top = rule.runOnIdle { checkNotNull(send.sourceSurface).positionInRoot().y }
                assertEquals("Resize handle follows the moving top border", top, handle.center.y, 1.5f)
            }
        }
        error("The overlay still owns the text after 24 frames")
    }

    /** At full progress the LTR text origin equals the target's left edge. */
    private fun assertLiveEditorMatches(
        landing: ComposerEditFlightGeometry,
        text: String,
    ) {
        val layout = checkNotNull(send.sourceLayout)
        assertEquals(text, layout.layoutInput.text.text)
        assertEquals(text.lines().size, layout.lineCount)
        val editor = checkNotNull(send.sourceEditor?.screenBounds())
        val viewport = checkNotNull(motion.editorViewport?.screenBounds())
        assertEquals("Text Y", editor.top, landing.textTarget.top, 1f)
        assertTrue("First line visible", editor.top >= viewport.top - 1f)
        assertTrue("Last line visible", editor.top + layout.size.height <= viewport.bottom + 1f)
        assertEquals("Text X", editor.left, landing.textTarget.left, 1f)
        assertEquals("Clip left", viewport.left, landing.textClip.left, 1f)
        assertEquals("Clip right", viewport.right, landing.textClip.right, 1f)
        assertEquals("Clip top", viewport.top, landing.textClip.top, 1f)
        assertEquals("Clip bottom", viewport.bottom, landing.textClip.bottom, 1f)
    }

    /** Keep the editor mounted while the tap prefills it and the same pill moves its controls below the text. */
    private fun mountEmptyComposer(
        text: String,
        motionEnabled: Boolean = true,
        direction: TextDirection = TextDirection.Unspecified,
    ): ComposerEditSource {
        lateinit var layout: TextLayoutResult
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides motionEnabled,
                    LocalComposerEditGeometryObserver provides { frames += it },
                ) {
                    ComposerMotionHost(send, editingId.value, motionEnabled = motionEnabled) {
                        motion = checkNotNull(LocalComposerEditMotion.current)
                        measurer = rememberTextMeasurer()
                        val style = MaterialTheme.typography.bodyLarge
                        val measuredStyle =
                            if (direction == TextDirection.Unspecified) style else style.copy(textDirection = direction)
                        layout = measurer.measure(text, style = measuredStyle)
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onPickFromGallery = {},
                                editingMessageId = editingId.value,
                                editingInitialText = editingId.value?.let { text },
                                composerFocus = focus,
                                softwareKeyboardController = null,
                                textState = draft,
                            )
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val bounds = Rect(Offset(180f, 160f), layout.size.toSize())
        return ComposerEditSource(
            messageIdHex = "ee".repeat(32),
            text = text,
            layout = layout,
            frameBoundsOnScreen = bounds.inflate(12f),
            textBoundsOnScreen = bounds,
            fill = Color.DarkGray,
            contentColor = Color.White,
            borderColor = Color.Transparent,
            strokeWidthPx = 0f,
            cornerRadiusPx = 16f,
            paragraphDirection = resolveEditParagraphDirection(layout),
        )
    }
}

/** Counts software keyboard show requests during edit-start composition tests. */
private class RecordingKeyboardController : SoftwareKeyboardController {
    var showCalls: Int = 0
        private set

    /** Records a software keyboard show request. */
    override fun show() {
        showCalls++
    }

    /** Ignores keyboard hide requests in focus-start tests. */
    override fun hide() = Unit
}
