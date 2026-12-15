package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Covers the change from an empty inline editor to a one-line edit above the action row. */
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

    /** A cached compact inset would move the text sideways as soon as the real editor starts drawing. */
    @Test
    fun lastOverlayTextAndClipMatchFirstLiveFrameAfterEmptyComposerExpands() {
        val source = mountEmptyComposer("Short edit")
        val compact = rule.runOnIdle { checkNotNull(motion.editorViewport?.screenBounds()) }
        rule.mainClock.autoAdvance = false
        rule.publishEditMotionState {
            motion.waitForImeRise = false
            assertTrue(motion.start(source))
            editingId.value = source.messageIdHex
            draft.beginEdit(source.messageIdHex, source.text)
            draft.focusRequestedForEdit = focus.requestFocus()
        }

        drawThroughHandoff()
        val sampled = frames.any { it.progress > 0f && it.progress < EDIT_COMPOSER_REVEAL_START }
        assertTrue("Sample the hidden composer before it reveals", sampled)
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
            if (rule.runOnIdle { !motion.hidesEditorText }) return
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
        assertEquals(1, layout.lineCount)
        val editor = checkNotNull(send.sourceEditor?.screenBounds())
        val viewport = checkNotNull(motion.editorViewport?.screenBounds())
        assertEquals("Text X", editor.left, landing.textTarget.left, 1f)
        assertEquals("Clip left", viewport.left, landing.textClip.left, 1f)
        assertEquals("Clip right", viewport.right, landing.textClip.right, 1f)
        assertEquals("Clip top", viewport.top, landing.textClip.top, 1f)
        assertEquals("Clip bottom", viewport.bottom, landing.textClip.bottom, 1f)
    }

    /** Keep the editor mounted while the tap prefills it and the same pill moves its controls below the text. */
    private fun mountEmptyComposer(text: String): ComposerEditSource {
        lateinit var layout: TextLayoutResult
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides true,
                    LocalComposerEditGeometryObserver provides { frames += it },
                ) {
                    ComposerMotionHost(send, editingId.value, motionEnabled = true) {
                        motion = checkNotNull(LocalComposerEditMotion.current)
                        layout = rememberTextMeasurer().measure(text, style = MaterialTheme.typography.bodyLarge)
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
