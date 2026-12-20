package dev.ipf.whitenoise.android.ui

import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_DRAFT_TOP_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerTextState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the production bar, real resized Android window and docked IME with a synthetic, unsent draft. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ComposerDraftNavigationAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private var value by mutableStateOf(TextFieldValue(longDraft, TextRange(longDraft.length)))
    private lateinit var sharedTextState: ComposerTextState
    private val userTextEdits: Long
        get() = sharedTextState.userTextEditRevision
    private var externalRevision by mutableStateOf(0)
    private var sends = 0
    private var imeAnimationRunning = false
    private var liveInput: InputConnection? = null

    /** Actual native selection does not retire resume intent; text edits do, external restoration does not. */
    @Test
    fun onlyUserTextChangesPublishResumeIntent() {
        renderWithKeyboard()
        val field = composeRule.onNode(hasSetTextAction())
        val baseline = userTextEdits
        field.performTextInputSelection(TextRange(2, 7))
        composeRule.waitForIdle()
        assertEquals(baseline, userTextEdits)
        field.performTextInput("replacement")
        composeRule.waitForIdle()
        assertEquals(baseline + 1, userTextEdits)
        composeRule.runOnUiThread {
            value = TextFieldValue("externally restored draft", TextRange(4))
            externalRevision += 1
        }
        composeRule.waitForIdle()
        assertEquals("external share/dictation revision is not a user edit", 0L, userTextEdits)
        field.performTextInput("!")
        composeRule.waitForIdle()
        assertEquals(1L, userTextEdits)
        assertEquals(0, sends)
    }

    /** Character/newline edits stay stable at the real IME's height cap; hide/show reflow retains navigation. */
    @Test
    fun typingAndRealImeReflowPreserveNavigation() {
        renderWithKeyboard()
        val field = composeRule.onNode(hasSetTextAction())
        val bounds = field.fetchSemanticsNode().boundsInRoot
        val action = composeRule.onNodeWithTag(COMPOSER_DRAFT_TOP_TAG)
        val actionBounds = action.fetchSemanticsNode().boundsInRoot
        composeRule.mainClock.autoAdvance = false
        try {
            for (edit in listOf("x", "x", "x", "\n", "a")) {
                field.performTextInput(edit)
                repeat(TEXT_EDIT_OBSERVATION_FRAMES) {
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule.waitForIdle()
                    action.assertIsDisplayed()
                    assertEquals(bounds, field.fetchSemanticsNode().boundsInRoot)
                    assertEquals(actionBounds, action.fetchSemanticsNode().boundsInRoot)
                    field.assertIsFocused()
                    assertTrue(imeVisible())
                }
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        val edited = value
        assertEquals(longDraft + "xxx\na", edited.text)
        assertEquals(TextRange(edited.text.length), edited.selection)
        changeKeyboardVisibility(show = false)
        action.assertIsDisplayed()
        changeKeyboardVisibility(show = true)
        action.assertIsDisplayed()
        field.assertIsFocused()
        assertEquals(edited.text, value.text)
        assertEquals(edited.selection, value.selection)
        continueTyping(edited.text)
        action.assertIsDisplayed()
        field.assertIsFocused()
        assertTrue(imeVisible())
        assertEquals(0, sends)
    }

    /** Complete the final word through the IME's connection without moving its cursor or composing region. */
    private fun continueTyping(before: String) {
        composeRule.runOnIdle {
            // A composing IME commits the whole word. A non-composing one inserts only the new character.
            val edit = if (value.composition == null) "b" else "ab"
            assertTrue("keyboard rejected the edit", checkNotNull(liveInput).commitText(edit, 1))
        }
        composeRule.waitForIdle()
        assertEquals(before + "b", value.text)
        assertEquals(TextRange(before.length + 1), value.selection)
    }

    /** The top action interrupts active reading momentum without changing focus, keyboard, draft or selection. */
    @Test
    fun topActionCancelsFlingWithoutEditingOrKeyboardChanges() {
        renderWithKeyboard()
        val field = composeRule.onNode(hasSetTextAction())
        val before = value
        composeRule.onNodeWithTag(COMPOSER_DRAFT_TOP_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            startReadingFling(field)
            composeRule.onNodeWithTag(COMPOSER_DRAFT_TOP_TAG).assertIsDisplayed().performClick()
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            assertEquals(0f, scroll(), 1f)
            composeRule.mainClock.advanceTimeBy(FLING_OBSERVATION_MS)
            composeRule.waitForIdle()
            assertEquals("cancelled momentum must not resume", 0f, scroll(), 1f)
            composeRule.onNodeWithTag(COMPOSER_DRAFT_TOP_TAG).assertDoesNotExist()
            field.assertIsFocused()
            assertTrue(imeVisible())
            assertEquals(before, value)
            assertEquals(0, sends)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Allows queued frame startup, then proves movement with the finger released before testing cancellation. */
    private fun startReadingFling(field: SemanticsNodeInteraction) {
        val touchSlop = ViewConfiguration.get(composeRule.activity).scaledTouchSlop
        field.performTouchInput {
            // A docked keyboard can leave a viewport shorter than touch slop.
            // Start inside the field, then retain the gesture as it crosses its bounds.
            val distance = maxOf(height - 12f, touchSlop * 4f)
            down(center)
            moveTo(Offset(center.x, center.y - distance / 2f), delayMillis = 16)
            moveTo(Offset(center.x, center.y - distance), delayMillis = 16)
            up()
        }
        repeat(FLING_STARTUP_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        val beforeMomentum = scroll()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertTrue("fixture must have active momentum after frame startup", scroll() > beforeMomentum)
    }

    /** Owns no account, draft store or send transport; only real platform geometry and the production composer. */
    private fun renderWithKeyboard() {
        configureResizingWindow()
        setKeyboardContent {
            WhiteNoiseTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> sends++ },
                            onPickFromGallery = {},
                            onPickDocument = {},
                            initialDraft = value,
                            onDraftChange = { draftValue, _ -> value = draftValue },
                            textState =
                                rememberComposerTextState(
                                    draftKey = "navigation-fixture",
                                    initialDraft = value,
                                    externalRevision = externalRevision,
                                ).also { sharedTextState = it },
                        )
                    }
                }
            }
        }
        val field = composeRule.onNode(hasSetTextAction())
        // A cold launch can compose the field before Android will accept the first IME request.
        composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) {
            composeRule.runOnUiThread { composeRule.activity.hasWindowFocus() }
        }
        field.performClick().performTextInputSelection(TextRange(value.text.length))
        composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { imeGeometrySettled(show = true) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(COMPOSER_DRAFT_TOP_TAG).assertIsDisplayed()
    }

    /** Forward the platform request unchanged and capture each replacement connection after reflow. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun setKeyboardContent(content: @Composable () -> Unit) {
        composeRule.setContent {
            InterceptPlatformTextInput(
                interceptor = { request, nextHandler ->
                    try {
                        nextHandler.startInputMethod(
                            object : PlatformTextInputMethodRequest {
                                /** Observe the actual connection created for this window by Compose. */
                                override fun createInputConnection(outAttributes: EditorInfo): InputConnection =
                                    request.createInputConnection(outAttributes).also { liveInput = it }
                            },
                        )
                    } finally {
                        liveInput = null
                    }
                },
                content = content,
            )
        }
    }

    /** Observes the real IME animation end without replacing the child's production inset handling. */
    @Suppress("DEPRECATION")
    private fun configureResizingWindow() {
        composeRule.runOnUiThread {
            composeRule.activity.enableEdgeToEdge()
            val window = composeRule.activity.window
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            ViewCompat.setWindowInsetsAnimationCallback(
                window.decorView,
                object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    /** Prevents exact-bounds checks from starting during a platform-owned keyboard animation. */
                    override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) imeAnimationRunning = true
                    }

                    /** Forwards unchanged animation insets so descendants retain production IME geometry. */
                    override fun onProgress(
                        insets: WindowInsetsCompat,
                        runningAnimations: List<WindowInsetsAnimationCompat>,
                    ): WindowInsetsCompat = insets

                    /** Allows checking final docked/hidden geometry only after the platform animation completes. */
                    override fun onEnd(animation: WindowInsetsAnimationCompat) {
                        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) imeAnimationRunning = false
                    }
                },
            )
        }
    }

    /** Requires a real positive docked inset or zero hidden inset, with no pending IME animation. */
    private fun imeGeometrySettled(show: Boolean): Boolean =
        composeRule.runOnUiThread {
            val insets = ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView)
            val bottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: return@runOnUiThread false
            insets.isVisible(WindowInsetsCompat.Type.ime()) == show &&
                (if (show) bottom > 0 else bottom == 0) &&
                !imeAnimationRunning
        }

    /** Reads the actual platform inset rather than substituting a test-only available-height change. */
    private fun imeVisible(): Boolean =
        composeRule.runOnUiThread {
            ViewCompat
                .getRootWindowInsets(composeRule.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }

    /** Exercises actual keyboard reflow while retaining the same editor owner and selection. */
    private fun changeKeyboardVisibility(show: Boolean) {
        composeRule.runOnUiThread {
            val controller = ViewCompat.getWindowInsetsController(composeRule.activity.window.decorView)
            checkNotNull(controller)
            if (show) controller.show(WindowInsetsCompat.Type.ime()) else controller.hide(WindowInsetsCompat.Type.ime())
        }
        composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { imeGeometrySettled(show) }
        composeRule.waitForIdle()
    }

    /** Uses the production editor's exported scroll owner to distinguish a live fling from a final-idle result. */
    private fun scroll(): Float =
        composeRule
            .onNode(hasSetTextAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()

    private companion object {
        const val KEYBOARD_TIMEOUT_MS = 10_000L
        const val FLING_OBSERVATION_MS = 1000L
        const val FLING_STARTUP_FRAMES = 3
        const val TEXT_EDIT_OBSERVATION_FRAMES = 24

        // A trailing separator keeps the real IME from starting a new composing word after the baseline capture.
        val longDraft = (1..80).joinToString("\n") { "Synthetic device draft line $it" } + "\na "
    }
}
