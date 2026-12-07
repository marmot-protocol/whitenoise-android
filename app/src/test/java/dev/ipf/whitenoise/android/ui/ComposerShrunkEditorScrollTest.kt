package dev.ipf.whitenoise.android.ui

import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerOverlayBackRegistrar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ComposerShrunkEditorScrollTest : ComposerExpansionTestBase() {
    /** Mouse wheel scrolls the shrunk editor without resizing it. */
    @Test
    fun mouseWheelScrollsTheShrunkEditorWithoutResizingIt() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        prepareShrunkDraftAtEnd(draft)

        val shrunkHeight = composerHeight()
        val before = editorScrollValue()

        pillSurface().performMouseInput {
            moveTo(Offset(center.x, height * 0.5f))
            scroll(-1f)
        }
        composeRule.waitForIdle()

        val delta = editorScrollValue() - before
        assertTrue("a wheel tick must move the editor viewport", delta != 0f)
        val expectedStep = with(composeRule.density) { 64.dp.toPx() }
        assertEquals(
            "a wheel tick must travel the density-scaled step, not raw pixels",
            expectedStep,
            abs(delta),
            1f,
        )
        assertEquals("wheel scrolling must never resize the composer", shrunkHeight, composerHeight(), 1f)
    }

    /**
     * Mouse and stylus drags are drag-select by platform convention: the
     * reading-scroll owner must only arbitrate finger drags, so a vertical
     * mouse drag over the shrunk editor reaches the text field's selection
     * handlers instead of being consumed as a scroll.
     */
    @Test
    fun aVerticalMouseDragIsLeftToDragSelectionNotConsumedAsAScroll() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        composeRule.waitForIdle()
        resizeGesture().performTouchInput {
            swipe(center, Offset(center.x, center.y + 220f), durationMillis = 320)
        }
        composeRule.waitForIdle()

        pillSurface().performMouseInput {
            moveTo(Offset(center.x, height * 0.35f))
            press()
            moveTo(Offset(center.x, height * 0.8f))
            release()
        }
        composeRule.waitForIdle()

        // Drag-select may legitimately scroll to follow the extending
        // selection; the ownership contract is that the selection actually
        // extends instead of the drag being consumed as a reading scroll.
        val selection = editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        assertTrue(
            "a mouse drag must extend the text selection, got $selection",
            !selection.collapsed,
        )
        assertEquals("drag selection must not change the draft", draft, editorText(editor))
    }

    /** A finger can read an overflowing unfocused draft without opening the keyboard. */
    @Test
    fun unfocusedDraftDragScrollsWithoutEnteringEditingMode() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.assertIsNotFocused()
        val before = editorScrollValue()

        pillSurface().performTouchInput {
            swipe(Offset(center.x, height * 0.8f), Offset(center.x, height * 0.3f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        assertTrue("the reader drag must advance the draft", editorScrollValue() > before)
        editor.assertIsNotFocused()
        assertEquals(draft, editorText(editor))
    }

    /** Shrunk editor scrolls both ways without resizing or editing the draft. */
    @Test
    fun shrunkEditorScrollsBothWaysWithoutResizingOrEditingTheDraft() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        prepareShrunkDraftAtEnd(draft)
        val editor = composeRule.onNode(hasSetTextAction())

        val shrunkHeight = composerHeight()
        val end = editorScrollValue()

        pillSurface().performTouchInput {
            swipe(Offset(center.x, height * 0.35f), Offset(center.x, height * 0.8f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        val towardStart = editorScrollValue()
        assertTrue("a downward swipe must move toward the first line", towardStart < end)
        // A user scroll must survive the next layout passes untouched.
        composeRule.waitForIdle()
        assertEquals(towardStart, editorScrollValue(), 0.5f)

        pillSurface().performTouchInput {
            swipe(Offset(center.x, height * 0.8f), Offset(center.x, height * 0.35f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        assertTrue("an upward swipe must move back toward the end", editorScrollValue() > towardStart)

        assertEquals("editor drags must never resize the composer", shrunkHeight, composerHeight(), 1f)
        assertEquals("user scrolling must not change the draft", draft, editorText(editor))
    }

    /** Accessibility scroll action moves the shrunk editor viewport. */
    @Test
    fun accessibilityScrollActionMovesTheShrunkEditorViewport() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        prepareShrunkDraftAtEnd(draft)

        val before = editorScrollValue()
        assertTrue(before > 0f)

        composeRule
            .onNode(hasSetTextAction())
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -48f) }
        composeRule.waitForIdle()

        assertTrue("ScrollBy must move the editor viewport", editorScrollValue() < before)
    }

    /**
     * Accessibility services branch on the ScrollBy action's result: a
     * boundary or zero-delta invocation must report failure so the service can
     * announce the edge or move to another scroll container, instead of a
     * false success from an unmoved viewport.
     */
    @Test
    fun accessibilityScrollActionReportsFailureAtBoundariesAndForZeroDelta() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        render(draft)
        composeRule.onNode(hasSetTextAction()).performClick()
        composeRule.waitForIdle()
        resizeGesture().performTouchInput {
            swipe(center, Offset(center.x, center.y + 220f), durationMillis = 320)
        }
        composeRule.waitForIdle()

        fun invokeScrollBy(y: Float): Boolean {
            var handled = false
            composeRule.runOnUiThread {
                handled =
                    composeRule
                        .onNode(hasSetTextAction())
                        .fetchSemanticsNode()
                        .config[SemanticsActions.ScrollBy]
                        .action
                        ?.invoke(0f, y) == true
            }
            composeRule.waitForIdle()
            return handled
        }

        // Scroll hard to the top; the final over-scroll must report failure.
        while (editorScrollValue() > 0f) {
            val moved = invokeScrollBy(-10_000f) || editorScrollValue() == 0f
            assertTrue("moving toward the top must report success", moved)
        }
        assertEquals(0f, editorScrollValue(), 0.5f)
        assertTrue("an over-scroll at the top boundary must report failure", !invokeScrollBy(-48f))
        assertTrue("a zero delta must report failure", !invokeScrollBy(0f))

        assertTrue("scrolling away from the boundary must report success", invokeScrollBy(96f))
        assertTrue(editorScrollValue() > 0f)
    }

    /** Editing after a reading scroll restores caret following. */
    @Test
    fun editingAfterAReadingScrollRestoresCaretFollowing() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInputSelection(TextRange(draft.length))
        composeRule.waitForIdle()
        resizeGesture().performTouchInput {
            swipe(center, Offset(center.x, center.y + 220f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        val end = editorScrollValue()

        pillSurface().performTouchInput {
            swipe(Offset(center.x, height * 0.35f), Offset(center.x, height * 0.8f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        assertTrue(editorScrollValue() < end)

        // The caret is still at the end of the draft; typing must re-expose it
        // with the smallest necessary correction.
        editor.performTextInput("!")
        composeRule.waitForIdle()

        val maxScroll =
            composeRule
                .onNode(hasSetTextAction())
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
                .maxValue()
        assertEquals("an edit must bring the active caret back into view", maxScroll, editorScrollValue(), 1f)
        assertTrue(editorText(editor).endsWith("!"))
    }

    /** User selected expansion mode survives an orientation change. */
    @Test
    fun userSelectedExpansionModeSurvivesAnOrientationChange() {
        val draft = longDraft()
        var landscape by mutableStateOf(false)
        renderRotatable(draft) { landscape }
        composeRule.waitForIdle()

        performAccessibleResizeAction()
        composeRule.waitForIdle()
        val fullScreenHeight = composerHeight()
        assertTrue("full-screen mode should consume most of the viewport", fullScreenHeight > 500f)

        landscape = true
        composeRule.waitForIdle()

        val rotatedHeight = composerHeight()
        val rotatedViewportPx =
            with(composeRule.density) { 340.dp.toPx() }
        assertTrue(
            "the user's full-screen choice must survive rotation " +
                "(rotated=$rotatedHeight viewport=$rotatedViewportPx)",
            rotatedHeight > rotatedViewportPx * 0.6f,
        )
        composeRule.onNodeWithText(draft).assertExists()
    }

    /** Full screen handle stays below and does not activate the top bar. */
    @Test
    fun fullScreenHandleStaysBelowAndDoesNotActivateTheTopBar() {
        var topBarClicks = 0
        render(
            draft = longDraft(),
            topInteractionClearance = 64.dp,
            onTopBarClick = { topBarClicks += 1 },
        )

        performAccessibleResizeAction()
        composeRule.waitForIdle()
        val fullScreenHandle = composerControlBounds(R.string.composer_resize)
        val fullScreenHeight = composerHeight()
        assertTrue("full-screen resize target must stay below top-bar interactions", fullScreenHandle.top >= 64f)
        assertEquals("prototype surface top clearance", 64f + statusBarInsetPx + 24f, fullScreenHandle.top, 1f)

        resizeGesture().performTouchInput { click(center) }
        composeRule.waitForIdle()

        assertEquals("resize handle tap must not reach the top bar", 0, topBarClicks)
        assertTrue("resize handle tap must not collapse full screen", abs(composerHeight() - fullScreenHeight) <= 1f)
        assertResizeHandleToggleLabel(R.string.composer_collapse)
    }

    /** First line center tap targets the editor without changing expansion. */
    @Test
    fun firstLineCenterTapTargetsTheEditorWithoutChangingExpansion() {
        val draft = longDraft()
        render(draft)
        val editor = composeRule.onNodeWithText(draft)
        val resizeBounds = resizeGesture().fetchSemanticsNode().boundsInRoot
        val editorBounds = editor.fetchSemanticsNode().boundsInRoot
        val initialHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height

        assertTrue("editor must start below the resize target", editorBounds.top >= resizeBounds.bottom)
        editor.performClick()
        editor.assertIsFocused()
        editor.performTouchInput { click(Offset(width / 2f, 8f)) }
        composeRule.waitForIdle()

        editor.assertIsFocused()
        assertResizeHandleToggleLabel(R.string.composer_expand_full_screen)
        val finalHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height
        assertTrue("editor tap must not resize the composer", abs(finalHeight - initialHeight) <= 1f)
    }

    /** Focus dismissal must not reinterpret Back as an explicit resize choice. */
    @Test
    fun focusedBackDismissesInputWithoutChangingTheSelectedExpansion() {
        var overlayCallback: OnBackInvokedCallback? = null
        var overlayPriority: Int? = null
        val registrar =
            ComposerOverlayBackRegistrar { priority, callback ->
                overlayPriority = priority
                overlayCallback = callback
                { if (overlayCallback === callback) overlayCallback = null }
            }
        val draft = longDraft()
        render(draft, registrar)
        val editor = composeRule.onNodeWithText(draft)

        editor.performClick()
        editor.assertIsFocused()
        performAccessibleResizeAction()
        composeRule.waitForIdle()
        assertResizeHandleToggleLabel(R.string.composer_collapse)
        assertEquals(OnBackInvokedDispatcher.PRIORITY_OVERLAY, overlayPriority)

        composeRule.runOnIdle { checkNotNull(overlayCallback).onBackInvoked() }
        composeRule.waitForIdle()

        assertResizeHandleToggleLabel(R.string.composer_collapse)
        assertNull("losing focus must release the overlay callback", overlayCallback)
        editor.assertIsNotFocused()
    }
}
