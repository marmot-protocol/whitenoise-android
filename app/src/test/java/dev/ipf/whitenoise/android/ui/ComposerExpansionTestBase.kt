package dev.ipf.whitenoise.android.ui

import android.content.res.Configuration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerOverlayBackRegistrar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerResizeStripHeight
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import kotlin.math.abs
import kotlin.math.max

/** Shared real-ComposerBar fixture for the expansion and shrunk-editor behaviour tests. */
abstract class ComposerExpansionTestBase {
    @get:Rule
    val composeRule = createComposeRule()

    protected val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    protected val keyboard = RecordingKeyboard()

    protected lateinit var focusManager: FocusManager

    /** Establishes a real full-to-compact resize with an end caret before exercising reading scroll. */
    protected fun prepareShrunkDraftAtEnd(draft: String) {
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInputSelection(TextRange(draft.length))
        performAccessibleResizeAction()
        composeRule.waitForIdle()
        val expandedHeight = composerHeight()
        resizeGesture().performTouchInput {
            swipe(center, Offset(center.x, center.y + 220f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        assertTrue("the fixture must actually shrink the composer", composerHeight() < expandedHeight - 1f)
        val range = editor.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("the shrunk editor must have overflowing text", range.maxValue() > 0f)
        assertEditorState(editor, draft, TextRange(draft.length))
    }

    protected fun pillSurface() = composeRule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG)

    protected fun editorText(editor: androidx.compose.ui.test.SemanticsNodeInteraction): String =
        editor
            .fetchSemanticsNode()
            .config[SemanticsProperties.EditableText]
            .text

    protected fun editorScrollValue(): Float =
        composeRule
            .onNode(hasSetTextAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()

    /** Renders the composer under a configuration that flips with [landscape]. */
    protected fun renderRotatable(
        draft: String,
        landscape: () -> Boolean,
    ) {
        var value by mutableStateOf(TextFieldValue(draft))
        composeRule.setContent {
            val base = LocalConfiguration.current
            val rotated = landscape()
            val configuration =
                remember(rotated) {
                    Configuration(base).apply {
                        orientation =
                            if (rotated) {
                                Configuration.ORIENTATION_LANDSCAPE
                            } else {
                                Configuration.ORIENTATION_PORTRAIT
                            }
                        screenWidthDp = if (rotated) 780 else 360
                        screenHeightDp = if (rotated) 360 else 780
                    }
                }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                WhiteNoiseTheme {
                    Surface(
                        modifier =
                            Modifier
                                .width(if (rotated) 720.dp else 360.dp)
                                .height(if (rotated) 340.dp else 720.dp),
                    ) {
                        Box(contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onPickFromGallery = {},
                                onPickDocument = {},
                                dictationController = null,
                                dictationAccountRef = null,
                                dictationGroupIdHex = null,
                                initialDraft = value,
                                onDraftChange = { draftValue, _ -> value = draftValue },
                                modifier = Modifier.testTag(TAG),
                            )
                        }
                    }
                }
            }
        }
    }

    /** Renders the production composer in a fixed viewport and configurable text environment. */
    internal fun render(
        draft: String,
        overlayBackRegistrar: ComposerOverlayBackRegistrar? = null,
        dictationController: ConversationDictationController? = null,
        width: Int = 360,
        topInteractionClearance: Dp = 0.dp,
        onTopBarClick: (() -> Unit)? = null,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
    ) {
        var value by mutableStateOf(TextFieldValue(draft))
        composeRule.setContent {
            val density = LocalDensity.current
            statusBarInsetPx = WindowInsets.statusBars.getTop(density)
            CompositionLocalProvider(
                LocalLayoutDirection provides layoutDirection,
                LocalDensity provides Density(density.density, fontScale),
                LocalSoftwareKeyboardController provides keyboard,
            ) {
                focusManager = LocalFocusManager.current
                WhiteNoiseTheme {
                    Surface(modifier = Modifier.width(width.dp).height(720.dp)) {
                        Box(contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onPickFromGallery = {},
                                onPickDocument = {},
                                dictationController = dictationController,
                                dictationAccountRef = dictationController?.let { ACCOUNT },
                                dictationGroupIdHex = dictationController?.let { GROUP },
                                initialDraft = value,
                                onDraftChange = { draftValue, _ -> value = draftValue },
                                overlayBackRegistrar = overlayBackRegistrar,
                                topInteractionClearance = topInteractionClearance,
                                modifier = Modifier.testTag(TAG),
                            )
                            if (onTopBarClick != null) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopCenter)
                                        .fillMaxWidth()
                                        .height(topInteractionClearance)
                                        .clickable(onClick = onTopBarClick),
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Suppress("MaxLineLength")
    internal fun idleDictationController(draft: TextFieldValue): ConversationDictationController =
        ConversationDictationController(
            platform =
                object : ConversationDictationPlatform {
                    override fun hasRecordAudioPermission() = true

                    override fun recognitionAvailable() = true

                    override fun createSession(
                        listener: ConversationDictationRecognitionListener,
                    ): ConversationDictationRecognitionSession =
                        object : ConversationDictationRecognitionSession {
                            override fun start() = Unit

                            override fun stop() = Unit

                            override fun cancel() = Unit

                            override fun destroy() = Unit
                        }
                },
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, 0L) },
            writeDraft = { _, _, _, _ -> 0L },
            disclosureAccepted = { true },
            markDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            elapsedRealtime = { 0L },
        )

    /** The pointer target occupies only the existing border padding. */
    protected fun resizeGesture() = composeRule.onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG, useUnmergedTree = true)

    protected var statusBarInsetPx = 0

    /** Finds the accessible control used to exercise explicit height changes. */
    protected fun resizeHandle() = composeRule.onNodeWithContentDescription(app.getString(R.string.composer_resize))

    /** Reads the outer composer height in root coordinates after layout settles. */
    protected fun composerHeight() = composerBounds().height

    /** Uses the outer semantics bounds so height assertions include the full bottom cluster. */
    protected fun composerBounds(): Rect =
        composeRule
            .onNodeWithTag(TAG)
            .fetchSemanticsNode()
            .boundsInRoot

    /** Captures outer, pill, and editor bounds in the same root coordinate space. */
    protected fun composerGeometry() =
        ComposerGeometry(
            composer = composerBounds(),
            pill =
                composeRule
                    .onNodeWithTag(COMPOSER_PILL_SURFACE_TAG, useUnmergedTree = true)
                    .fetchSemanticsNode()
                    .boundsInRoot,
            editor = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot,
        )

    protected fun assertTextFitsInsidePill(geometry: ComposerGeometry) {
        assertTrue(
            "editor must stay inside the pill's leading edge",
            geometry.editor.left >= geometry.pill.left - 1f,
        )
        assertTrue(
            "editor must stay inside the pill's trailing edge",
            geometry.editor.right <= geometry.pill.right + 1f,
        )
        assertTrue(
            "editor must stay inside the pill's top edge",
            geometry.editor.top >= geometry.pill.top - 1f,
        )
        assertTrue(
            "editor must stay inside the pill's bottom edge",
            geometry.editor.bottom <= geometry.pill.bottom + 1f,
        )
    }

    protected fun assertExpandedSendInset(layoutDirection: LayoutDirection) {
        val surface =
            composeRule
                .onNodeWithTag(COMPOSER_PILL_SURFACE_TAG, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
        val send = composerControlBounds(R.string.send)

        val sendNode = composeRule.onNodeWithContentDescription(app.getString(R.string.send)).fetchSemanticsNode()
        assertTrue(
            "Send keeps its accessible touch target around the visual disc",
            sendNode.touchBoundsInRoot.width >= 40f && sendNode.touchBoundsInRoot.height >= 48f,
        )
        assertTrue("Send keeps its center inside the toolbar", send.center.y <= surface.bottom - 24f + 1f)
        if (layoutDirection == LayoutDirection.Ltr) {
            assertTrue("LTR Send must keep end breathing room", surface.right - send.right >= 4f)
        } else {
            assertTrue("RTL Send must keep end breathing room", send.left - surface.left >= 4f)
        }
    }

    /** Samples each animation frame and optionally checks that growth stays bottom anchored. */
    protected fun sampleComposerHeights(
        frameCount: Int = 20,
        expectedBottom: Float? = null,
    ): List<Float> =
        buildList {
            repeat(frameCount) {
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.runOnIdle { }
                val bounds = composerBounds()
                expectedBottom?.let { bottom ->
                    assertTrue(
                        "composer bottom must remain anchored during resize: $bottom -> ${bounds.bottom}",
                        abs(bounds.bottom - bottom) <= 1f,
                    )
                }
                add(bounds.height)
            }
        }

    /** Allows a pixel of layout rounding while asserting the bottom edge stays fixed. */
    protected fun assertComposerBottom(expectedBottom: Float) {
        val actualBottom = composerBounds().bottom
        assertTrue(
            "composer bottom must remain anchored: $expectedBottom -> $actualBottom",
            abs(actualBottom - expectedBottom) <= 1f,
        )
    }

    /** Restores automatic frame advancement even when a frame assertion fails. */
    protected fun <T> withManualClock(block: () -> T): T {
        composeRule.mainClock.autoAdvance = false
        return try {
            block()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Rejects a reverse jump across sampled resize frames, allowing one pixel of rounding. */
    protected fun assertMonotonic(
        heights: List<Float>,
        increasing: Boolean,
    ) {
        heights.zipWithNext().forEach { (before, after) ->
            if (increasing) {
                assertTrue("composer height must not reverse while expanding: $before -> $after", after >= before - 1f)
            } else {
                assertTrue("composer height must not reverse while collapsing: $before -> $after", after <= before + 1f)
            }
        }
    }

    /** Checks focus, draft text, and selection together after a resize or send transition. */
    protected fun assertEditorState(
        editor: androidx.compose.ui.test.SemanticsNodeInteraction,
        draft: String,
        selection: TextRange,
    ) {
        editor.assertIsFocused()
        assertEquals(draft, editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    /** Invokes the named non-drag resize path retained for accessibility services. */
    protected fun performAccessibleResizeAction() {
        val action = resizeHandle().fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        composeRule.runOnUiThread {
            assertTrue("the accessibility resize action must handle the request", action.action())
        }
    }

    /** Asserts the current label of the named accessibility resize action. */
    protected fun assertResizeHandleToggleLabel(labelRes: Int) {
        val label =
            resizeHandle()
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single()
                .label
        assertEquals(app.getString(labelRes), label)
    }

    protected fun composerControlBounds(contentDescriptionRes: Int) =
        composeRule
            .onNodeWithContentDescription(app.getString(contentDescriptionRes))
            .fetchSemanticsNode()
            .boundsInRoot

    protected fun longDraft(): String =
        "A thoughtful long message starts here.\n" +
            "It keeps growing naturally line by line.\n" +
            "The controls remain easy to reach.\n" +
            "Nothing in the draft is replaced.\n" +
            "The final paragraph stays visible while editing."

    /** Expands an empty composer through its accessible resize action. */
    protected fun expandEmptyComposer() {
        performAccessibleResizeAction()
        composeRule.waitForIdle()
        assertResizeHandleToggleLabel(R.string.composer_collapse)
    }

    /**
     * Taps each sampled blank point twice: from an unfocused editor, then again while focused with
     * the keyboard dismissed. Both must request the keyboard without resizing or editing the draft.
     */
    protected fun assertBlankTapsOpenKeyboard(
        width: Int = 360,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
    ) {
        render("", width = width, layoutDirection = layoutDirection, fontScale = fontScale)
        expandEmptyComposer()
        val expandedHeight = composerHeight()
        val editor = composeRule.onNode(hasSetTextAction())
        val points = blankComposerPoints()
        assertTrue("no blank toolbar gap was found", points.toolbarGaps.isNotEmpty())
        assertTrue("no blank editor padding was found", points.editorPadding.isNotEmpty())

        for (point in points.toolbarGaps + points.editorPadding) {
            composeRule.runOnIdle { focusManager.clearFocus(force = true) }
            editor.assertIsNotFocused()
            val unfocusedShows = keyboard.shows
            composeRule.onRoot().performTouchInput { click(point) }
            composeRule.waitForIdle()
            editor.assertIsFocused()
            assertTrue("blank tap at $point must show the keyboard", keyboard.shows > unfocusedShows)

            val focusedShows = keyboard.shows
            composeRule.onRoot().performTouchInput { click(point) }
            composeRule.waitForIdle()
            editor.assertIsFocused()
            assertTrue("repeat blank tap at $point must show the keyboard", keyboard.shows > focusedShows)

            assertResizeHandleToggleLabel(R.string.composer_collapse)
            assertTrue(
                "blank tap at $point must keep the expanded height",
                abs(composerHeight() - expandedHeight) <= 1f,
            )
            assertEquals("", editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
    }

    /** Touch bounds of every clickable, holdable or editable node, including minimum touch targets. */
    protected fun controlTouchBounds(): List<Rect> =
        listOf(
            SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick),
            SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick),
            hasSetTextAction(),
        ).flatMap { matcher ->
            composeRule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().map { it.touchBoundsInRoot }
        }

    /**
     * Scans the pill for points outside the resize strip, the rounded corners and every control's
     * touch target. Returns the first, middle and last of each group so every gap region is hit.
     */
    protected fun blankComposerPoints(): BlankPoints {
        val surface = pillSurface().fetchSemanticsNode().boundsInRoot
        val stripPx = with(composeRule.density) { ComposerResizeStripHeight.toPx() }
        val stripBottom = max(resizeGesture().fetchSemanticsNode().boundsInRoot.bottom, surface.top + stripPx)
        val controls = controlTouchBounds().map { it.inflate(BLANK_CONTROL_MARGIN_PX) }
        val send =
            composeRule
                .onNodeWithContentDescription(app.getString(R.string.send))
                .fetchSemanticsNode()
                .touchBoundsInRoot
        val toolbarGaps = mutableListOf<Offset>()
        val editorPadding = mutableListOf<Offset>()
        var y = stripBottom + BLANK_CONTROL_MARGIN_PX
        while (y < surface.bottom - BLANK_EDGE_INSET_PX) {
            var x = surface.left + BLANK_EDGE_INSET_PX
            while (x < surface.right - BLANK_EDGE_INSET_PX) {
                val point = Offset(x, y)
                val inCorner =
                    (x < surface.left + BLANK_CORNER_PX || x > surface.right - BLANK_CORNER_PX) &&
                        (y < surface.top + BLANK_CORNER_PX || y > surface.bottom - BLANK_CORNER_PX)
                if (!inCorner && controls.none { it.contains(point) }) {
                    when {
                        y >= send.top && y <= send.bottom -> toolbarGaps += point
                        y < send.top -> editorPadding += point
                    }
                }
                x += BLANK_SCAN_STEP_PX
            }
            y += BLANK_SCAN_STEP_PX
        }
        return BlankPoints(toolbarGaps.spread(), editorPadding.spread())
    }

    /** Keeps at most the first, middle and last point so each scan stays short. */
    protected fun List<Offset>.spread(): List<Offset> = if (size <= 3) this else listOf(first(), this[size / 2], last())

    protected data class BlankPoints(
        val toolbarGaps: List<Offset>,
        val editorPadding: List<Offset>,
    )

    /** Counts keyboard requests so focus alone cannot pass a blank-tap assertion. */
    protected class RecordingKeyboard : SoftwareKeyboardController {
        var shows = 0

        override fun show() {
            shows++
        }

        override fun hide() = Unit
    }

    protected data class ComposerGeometry(
        val composer: Rect,
        val pill: Rect,
        val editor: Rect,
    )

    protected companion object {
        const val TAG = "expandable-composer"
        const val ACCOUNT = "account"
        const val GROUP = "group"
        const val BLANK_CONTROL_MARGIN_PX = 4f
        const val BLANK_EDGE_INSET_PX = 4f
        const val BLANK_CORNER_PX = 24f
        const val BLANK_SCAN_STEP_PX = 6f
    }
}
