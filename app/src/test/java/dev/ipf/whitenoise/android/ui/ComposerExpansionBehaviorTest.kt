package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_ACCESSIBILITY_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_INDICATOR_TAG
import org.junit.Assert.assertEquals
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
@Suppress("LargeClass") // Expansion scenarios share one composer fixture; split by topic from a larger suite.
class ComposerExpansionBehaviorTest : ComposerExpansionTestBase() {
    /** A stationary resize-strip tap leaves expansion, draft, selection, and focus unchanged. */
    @Test
    fun stationaryResizeTapDoesNotExpandOrFocusTheComposer() {
        val draft = longDraft()
        val selection = TextRange(draft.indexOf("controls"))
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInputSelection(selection)
        val automaticHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height

        resizeGesture().performTouchInput { click(center) }
        composeRule.waitForIdle()

        val finalHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height
        assertTrue("a stationary handle tap must not resize", abs(finalHeight - automaticHeight) <= 1f)
        assertEditorState(editor, draft, selection)
        assertTrue(
            "the composer surface must not expose an ordinary click action",
            !pillSurface().fetchSemanticsNode().config.contains(SemanticsActions.OnClick),
        )
    }

    /** Short taps on unused padding and toolbar gaps of an empty expanded composer open the keyboard (#3857). */
    @Test
    fun emptyExpandedComposerBlankTapsOpenKeyboard() = assertBlankTapsOpenKeyboard()

    /** Mirrored geometry keeps the same blank-surface contract. */
    @Test
    fun emptyExpandedComposerBlankTapsOpenKeyboardInRtl() {
        assertBlankTapsOpenKeyboard(layoutDirection = LayoutDirection.Rtl)
    }

    /** Larger text moves the editor and toolbar without opening dead zones. */
    @Test
    fun emptyExpandedComposerBlankTapsOpenKeyboardAtLargeFont() = assertBlankTapsOpenKeyboard(fontScale = 1.5f)

    /** A narrow window packs controls closer without hiding the remaining gaps. */
    @Test
    fun emptyExpandedComposerBlankTapsOpenKeyboardInNarrowWindow() = assertBlankTapsOpenKeyboard(width = 280)

    /** The dedicated resize strip stays drag-only for an empty draft too. */
    @Test
    fun emptyComposerResizeStripTapDoesNotFocusOrShowKeyboard() {
        render("")
        expandEmptyComposer()
        val editor = composeRule.onNode(hasSetTextAction())

        resizeGesture().performTouchInput { click(center) }
        composeRule.waitForIdle()

        editor.assertIsNotFocused()
        assertEquals("the resize strip must never request the keyboard", 0, keyboard.shows)
        assertResizeHandleToggleLabel(R.string.composer_collapse)
    }

    /** Holding a blank gap stays a hold: no focus and no keyboard (#2563). */
    @Test
    fun blankSurfaceHoldDoesNotFocusOrShowKeyboard() {
        render("")
        expandEmptyComposer()
        val editor = composeRule.onNode(hasSetTextAction())
        val point = blankComposerPoints().toolbarGaps.first()

        composeRule.onRoot().performTouchInput { longClick(point) }
        composeRule.waitForIdle()

        editor.assertIsNotFocused()
        assertEquals("a held finger is not a request to type", 0, keyboard.shows)
    }

    /** A draft keeps its caret, selection and expansion when a toolbar gap is tapped. */
    @Test
    fun nonEmptyDraftBlankTapKeepsSelection() {
        val draft = longDraft()
        val selection = TextRange(draft.indexOf("controls"), draft.indexOf("controls") + "controls".length)
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInputSelection(selection)
        performAccessibleResizeAction()
        composeRule.waitForIdle()
        assertResizeHandleToggleLabel(R.string.composer_collapse)
        val shows = keyboard.shows

        composeRule.onRoot().performTouchInput { click(blankComposerPoints().toolbarGaps.first()) }
        composeRule.waitForIdle()

        assertEditorState(editor, draft, selection)
        assertEquals("a draft is outside the empty-surface contract", shows, keyboard.shows)
        assertResizeHandleToggleLabel(R.string.composer_collapse)
    }

    /** The named accessibility resize action still expands and collapses monotonically. */
    @Test
    fun accessibleResizeActionAnimatesExpansionAndCollapseMonotonically() {
        val draft = longDraft()
        val selection = TextRange(draft.indexOf("controls"))
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInputSelection(selection)
        editor.assertIsFocused()
        val automaticBounds = composerBounds()
        val automaticHeight = automaticBounds.height
        val fixedBottom = automaticBounds.bottom

        val expansionFrames =
            withManualClock {
                performAccessibleResizeAction()
                composeRule.runOnIdle { }
                sampleComposerHeights(expectedBottom = fixedBottom)
            }
        composeRule.waitForIdle()
        val fullHeight = composerHeight()
        assertComposerBottom(fixedBottom)

        assertMonotonic(expansionFrames + fullHeight, increasing = true)
        assertTrue(
            "accessible full-screen expansion must expose an intermediate animated height",
            expansionFrames.any { it > automaticHeight + 1f && it < fullHeight - 1f },
        )
        assertEditorState(editor, draft, selection)

        val collapseFrames =
            withManualClock {
                performAccessibleResizeAction()
                composeRule.runOnIdle { }
                sampleComposerHeights(expectedBottom = fixedBottom)
            }
        composeRule.waitForIdle()
        val collapsedHeight = composerHeight()
        assertComposerBottom(fixedBottom)

        assertMonotonic(collapseFrames + collapsedHeight, increasing = false)
        assertTrue(
            "full-screen collapse must expose an intermediate animated height",
            collapseFrames.any { it < fullHeight - 1f && it > collapsedHeight + 1f },
        )
        assertTrue("collapse should return to automatic height", abs(collapsedHeight - automaticHeight) <= 1f)
        assertEditorState(editor, draft, selection)
    }

    /**
     * The reported one-line alternating-collapse jitter: after a full-screen
     * collapse settles, consecutive frames must hold both the semantic scroll
     * offset and the rendered editor top perfectly still — for a caret at the
     * start, the middle, and the end of the draft. A measure-time caret
     * correction that re-fires per frame surfaces here as alternation.
     */
    @Test
    fun collapseSettlesWithoutAlternatingFramesForStartMiddleAndEndSelections() {
        val draft = longDraft()
        render(draft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        composeRule.waitForIdle()

        listOf(TextRange(0), TextRange(draft.length / 2), TextRange(draft.length)).forEach { selection ->
            editor.performTextInputSelection(selection)
            composeRule.waitForIdle()
            performAccessibleResizeAction()
            composeRule.waitForIdle()

            withManualClock {
                performAccessibleResizeAction()
                composeRule.runOnIdle { }
                // Drive well past the collapse animation before judging rest.
                sampleComposerHeights(frameCount = 30)
                val settledFrames =
                    buildList {
                        repeat(8) {
                            composeRule.mainClock.advanceTimeByFrame()
                            composeRule.runOnIdle { }
                            add(editorScrollValue() to composerGeometry().editor.top)
                        }
                    }
                assertEquals(
                    "the collapsed viewport must settle for selection $selection: $settledFrames",
                    1,
                    settledFrames.distinct().size,
                )
            }
            composeRule.waitForIdle()
            assertEquals("collapse must preserve the draft", draft, editorText(editor))
        }
    }

    /** Multiline controls share the bottom edge in reading order. */
    @Test
    fun multilineControlsShareTheBottomEdgeInReadingOrder() {
        render(longDraft())

        val emoji = composerControlBounds(R.string.open_emoji_picker)
        val attach = composerControlBounds(R.string.attach_options)
        val send = composerControlBounds(R.string.send)
        val resize = composerControlBounds(R.string.composer_resize)

        assertTrue(attach.center.x < emoji.center.x)
        assertTrue(emoji.center.x < send.center.x)
        assertEquals(emoji.center.y, send.center.y, 1f)
        assertEquals(attach.center.y, send.center.y, 1f)
        // Accessibility targets the whole surface; border gestures reserve no extra height.
        assertTrue("resize handle should meet the 48dp touch minimum", resize.height >= 48f)
        assertTrue("resize handle should stay wide", resize.width >= 96f)
        assertResizeHandleToggleLabel(R.string.composer_expand_full_screen)
    }

    /** The dedicated accessibility leaf keeps a large target without adding a visible handle. */
    @Test
    fun resizeAccessibilityUsesADedicatedTopEdgeLeafWithoutVisibleHandle() {
        render(longDraft())
        val target = composerControlBounds(R.string.composer_resize)
        val surface = pillSurface().fetchSemanticsNode().boundsInRoot
        assertEquals(surface.top, target.top, 1f)
        assertEquals(surface.width, target.width, 1f)
        assertEquals(48f, target.height, 1f)
        assertTrue(target.height >= 48f && target.width >= 96f)
        composeRule.onNodeWithTag(COMPOSER_RESIZE_INDICATOR_TAG, useUnmergedTree = true).assertDoesNotExist()
        val actions = resizeHandle().fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertTrue(actions.any { it.label == app.getString(R.string.composer_expand_full_screen) })
    }

    /** The resize action owns a dedicated semantics leaf without an ordinary click action. */
    @Test
    fun resizeAccessibilityActionOwnsADedicatedLeafWithoutClickBehavior() {
        render(longDraft())
        val node =
            composeRule
                .onNodeWithTag(COMPOSER_RESIZE_ACCESSIBILITY_TAG, useUnmergedTree = true)
                .fetchSemanticsNode()
        assertTrue("the resize target must remain a leaf", node.children.isEmpty())
        assertTrue(
            "the resize leaf must own the named expand action",
            node.config[SemanticsActions.CustomActions]
                .any { it.label == app.getString(R.string.composer_expand_full_screen) },
        )
        assertTrue(
            "the accessibility leaf must not restore ordinary tap behavior",
            !node.config.contains(SemanticsActions.OnClick),
        )
    }

    /** The dedicated border gesture stays above the first editable line with no outside reservation. */
    @Test
    fun resizeBorderDoesNotCoverTheEditorOrAddAnExpandedHeader() {
        val draft = longDraft()
        render(draft)
        val strip = resizeGesture().fetchSemanticsNode().boundsInRoot
        val surface = pillSurface().fetchSemanticsNode().boundsInRoot
        val editor = composeRule.onNodeWithText(draft).fetchSemanticsNode().boundsInRoot
        assertEquals(surface.top, strip.top, 1f)
        assertEquals(surface.width, strip.width, 1f)
        assertEquals(12f, strip.height, 1f)
        assertEquals(12f, editor.top - surface.top, 1f)
        assertTrue(editor.top >= strip.bottom)
    }

    @Test
    fun expandedSendKeepsCornerSafeInsetInLtr() {
        render(longDraft())

        assertExpandedSendInset(LayoutDirection.Ltr)
    }

    @Test
    fun expandedSendKeepsCornerSafeInsetInRtl() {
        render(longDraft(), layoutDirection = LayoutDirection.Rtl)

        assertExpandedSendInset(LayoutDirection.Rtl)
    }

    /** A short draft keeps its natural control row despite the higher automatic ceiling. */
    @Test
    fun twoLinesKeepTheExistingCompactComposer() {
        render("First line\nSecond line")

        val surface = pillSurface().fetchSemanticsNode().boundsInRoot
        val resize = resizeHandle().fetchSemanticsNode().boundsInRoot
        assertEquals(surface.top, resize.top, 1f)
        assertEquals(48f, resize.height, 1f)
        assertEquals(108f, surface.height, 1f)
        assertResizeHandleToggleLabel(R.string.composer_expand_full_screen)
    }

    /** Line thresholds animate monotonically and preserve focus draft and selection. */
    @Test
    fun lineThresholdsAnimateMonotonicallyAndPreserveFocusDraftAndSelection() {
        val twoLines = "First line\nSecond line"
        val threeLines = "$twoLines\nThird line"
        render(twoLines)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        editor.assertIsFocused()
        val compactHeight = composerHeight()

        val growthFrames =
            withManualClock {
                editor.performTextInputSelection(TextRange(twoLines.length))
                editor.performTextInput("\nThird line")
                composeRule.runOnIdle { }
                resizeGesture().assertExists()
                sampleComposerHeights()
            }
        composeRule.waitForIdle()
        val expandedHeight = composerHeight()

        assertMonotonic(growthFrames + expandedHeight, increasing = true)
        assertTrue("three-line activation must grow over multiple frames", expandedHeight > compactHeight + 16f)
        assertTrue(
            "three-line activation must expose an intermediate animated height",
            growthFrames.any { it > compactHeight + 1f && it < expandedHeight - 1f },
        )
        resizeHandle().assertExists()
        editor.assertIsFocused()
        assertEquals(threeLines, editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(
            TextRange(threeLines.length),
            editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )

        editor.performTextReplacement(twoLines)
        composeRule.waitForIdle()
        resizeHandle().assertExists()
        val expandedTwoLineHeight = composerHeight()

        val shrinkFrames =
            withManualClock {
                editor.performTextReplacement("First line")
                composeRule.runOnIdle { }
                sampleComposerHeights()
            }
        composeRule.waitForIdle()
        val collapsedHeight = composerHeight()

        assertMonotonic(shrinkFrames + collapsedHeight, increasing = false)
        assertTrue(
            "one-line deactivation must shrink over multiple frames",
            collapsedHeight < expandedTwoLineHeight - 16f,
        )
        assertTrue(
            "one-line deactivation must expose an intermediate animated height",
            shrinkFrames.any { it < expandedTwoLineHeight - 1f && it > collapsedHeight + 1f },
        )
        resizeHandle().assertIsDisplayed()
        editor.assertIsFocused()
        assertEquals("First line", editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(
            TextRange("First line".length),
            editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    /** One to two line growth keeps text inside the composer on every frame. */
    @Test
    fun oneToTwoLineGrowthKeepsTextInsideTheComposerOnEveryFrame() {
        val oneLine = "First line"
        val twoLines = "$oneLine\nSecond line"
        render(oneLine)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        val oneLineGeometry = composerGeometry()
        val fixedBottom = oneLineGeometry.composer.bottom

        val frames =
            withManualClock {
                editor.performTextReplacement(twoLines)
                buildList {
                    repeat(14) {
                        composeRule.mainClock.advanceTimeByFrame()
                        composeRule.runOnIdle { }
                        assertEquals(
                            twoLines,
                            editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
                        )
                        add(composerGeometry())
                    }
                }
            }

        frames.forEach { geometry ->
            assertTextFitsInsidePill(geometry)
            assertTrue(
                "natural text growth must preserve the composer bottom edge",
                abs(geometry.composer.bottom - fixedBottom) <= 1f,
            )
        }
        assertMonotonic(frames.map { it.composer.height }, increasing = true)
        assertMonotonic(frames.map { it.pill.height }, increasing = true)
        assertMonotonic(frames.map { it.editor.height }, increasing = true)
        assertEditorState(editor, twoLines, TextRange(twoLines.length))
        val allocatedHeight = frames.last().composer.height
        assertTrue(
            "two text lines must receive more composer height after the 160ms animation",
            allocatedHeight > oneLineGeometry.composer.height + 10f,
        )
        assertTrue(
            "the settled editor viewport must expose the newly added line",
            frames.last().editor.height > oneLineGeometry.editor.height + 10f,
        )
    }

    /** A wrapping bulk replacement keeps both outer and pill heights monotonic on every frame. */
    @Test
    fun bulkReplacementKeepsEveryFrameVisibleAndHeightMonotonic() {
        val initialDraft = "Short draft"
        val replacement = (1..24).joinToString("\n") { "Bulk paste caret frame $it stays visible." }
        render(initialDraft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        val initialGeometry = composerGeometry()

        val frames =
            withManualClock {
                editor.performTextReplacement(replacement)
                buildList {
                    repeat(20) {
                        composeRule.mainClock.advanceTimeByFrame()
                        composeRule.runOnIdle { }
                        assertEquals(
                            replacement,
                            editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
                        )
                        add(composerGeometry())
                    }
                }
            }
        composeRule.waitForIdle()
        val allFrames = listOf(initialGeometry) + frames + composerGeometry()

        allFrames.drop(1).forEach { geometry ->
            assertTrue("bulk replacement must retain non-zero composer bounds", geometry.composer.height > 0f)
            assertTrue("bulk replacement must retain non-zero editor bounds", geometry.editor.height > 0f)
            assertTextFitsInsidePill(geometry)
        }
        assertMonotonic(allFrames.map { it.composer.height }, increasing = true)
        assertMonotonic(allFrames.map { it.pill.height }, increasing = true)
        assertEditorState(editor, replacement, TextRange(replacement.length))
    }

    /** A newer compact replacement prevents an unsettled long value from restoring expansion. */
    @Test
    fun supersedingBulkReplacementCannotRestoreStaleExpandedMode() {
        val initialDraft = "Short draft"
        val staleReplacement = (1..24).joinToString("\n") { "Stale bulk line $it" }
        val committedReplacement = "Newest short draft"
        render(initialDraft)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()

        withManualClock {
            editor.performTextReplacement(staleReplacement)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.runOnIdle { }
            editor.performTextReplacement(committedReplacement)
            repeat(20) {
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.runOnIdle { }
                assertEquals(
                    committedReplacement,
                    editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
                )
                assertTrue("superseding edit must keep the editor visible", composerGeometry().editor.height > 0f)
            }
        }
        composeRule.waitForIdle()

        resizeHandle().assertIsDisplayed()
        assertEditorState(editor, committedReplacement, TextRange(committedReplacement.length))
    }

    /** A second long replacement supersedes the first while retaining an expanded final layout. */
    @Test
    fun supersedingBulkReplacementCanCommitANewerExpandedMode() {
        val staleReplacement = (1..24).joinToString("\n") { "Stale bulk line $it" }
        val committedReplacement = (1..18).joinToString("\n") { "Committed bulk line $it" }
        render("Short draft")
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()

        val frames =
            withManualClock {
                editor.performTextReplacement(staleReplacement)
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.runOnIdle { }
                editor.performTextReplacement(committedReplacement)
                buildList {
                    repeat(20) {
                        composeRule.mainClock.advanceTimeByFrame()
                        composeRule.runOnIdle { }
                        assertEquals(
                            committedReplacement,
                            editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
                        )
                        add(composerGeometry())
                    }
                }
            }
        composeRule.waitForIdle()

        frames.forEach { geometry ->
            assertTrue("superseding expanded edit must keep the editor visible", geometry.editor.height > 0f)
            assertTextFitsInsidePill(geometry)
        }
        resizeHandle().assertExists()
        assertEditorState(editor, committedReplacement, TextRange(committedReplacement.length))
    }

    /** Large-font RTL threshold growth remains bottom-anchored and monotonic on every frame. */
    @Test
    fun largeFontRtlThresholdReplacementStaysVisibleAndMonotonic() {
        val compact = "First line\nSecond line"
        val expanded = "$compact\nThird line"
        render(
            draft = compact,
            width = 300,
            layoutDirection = LayoutDirection.Rtl,
            fontScale = 1.45f,
        )
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        val initial = composerGeometry()

        val frames =
            withManualClock {
                editor.performTextReplacement(expanded)
                buildList {
                    repeat(20) {
                        composeRule.mainClock.advanceTimeByFrame()
                        composeRule.runOnIdle { }
                        add(composerGeometry())
                    }
                }
            }
        composeRule.waitForIdle()
        val allFrames = listOf(initial) + frames + composerGeometry()

        allFrames.drop(1).forEach { geometry ->
            assertTrue("large-font RTL replacement must keep non-zero editor bounds", geometry.editor.height > 0f)
            assertTrue(
                "large-font RTL replacement must remain bottom-anchored",
                abs(geometry.composer.bottom - initial.composer.bottom) <= 1f,
            )
            assertTextFitsInsidePill(geometry)
        }
        assertMonotonic(allFrames.map { it.composer.height }, increasing = true)
        assertMonotonic(allFrames.map { it.pill.height }, increasing = true)
        assertEditorState(editor, expanded, TextRange(expanded.length))
    }

    /** Wide threshold keeps editor and pill anchored on every frame. */
    @Test
    fun wideThresholdKeepsEditorAndPillAnchoredOnEveryFrame() {
        val twoLines = "First line\nSecond line"
        render(twoLines)
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performClick()
        val compact = composerGeometry()

        val frames =
            withManualClock {
                editor.performTextInputSelection(TextRange(twoLines.length))
                editor.performTextInput("\nThird line")
                buildList {
                    repeat(20) {
                        composeRule.mainClock.advanceTimeByFrame()
                        composeRule.runOnIdle { }
                        assertEquals(
                            "$twoLines\nThird line",
                            editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
                        )
                        add(composerGeometry())
                    }
                }
            }
        composeRule.waitForIdle()
        val allFrames = listOf(compact) + frames + composerGeometry()

        allFrames.forEach { geometry ->
            assertTextFitsInsidePill(geometry)
            assertTrue(
                "wide transition must keep the pill's leading edge fixed",
                abs(geometry.pill.left - compact.pill.left) <= 1f,
            )
            assertTrue(
                "wide transition must not slide the editor laterally",
                abs(geometry.editor.left - compact.editor.left) <= 1f,
            )
            assertTrue(
                "wide transition must preserve the composer bottom edge",
                abs(geometry.composer.bottom - compact.composer.bottom) <= 1f,
            )
        }
        assertMonotonic(allFrames.map { it.composer.height }, increasing = true)
        allFrames.forEach { geometry ->
            assertEquals("the shared surface keeps its full width", compact.pill.width, geometry.pill.width, 1f)
        }
        assertEditorState(editor, "$twoLines\nThird line", TextRange("$twoLines\nThird line".length))
    }

    /** Threshold draft with dictation and attachments settles without layout oscillation. */
    @Test
    fun thresholdDraftWithDictationAndAttachmentsSettlesWithoutLayoutOscillation() {
        val draft = "#938 close as done\nwin obtained\nthird line"

        render(
            draft = draft,
            dictationController = idleDictationController(TextFieldValue(draft)),
            width = 300,
        )

        resizeHandle().assertExists()
        val settledHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height

        repeat(6) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.waitForIdle()

        resizeHandle().assertExists()
        val finalHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height
        assertTrue("the unchanged draft must keep one composer height", abs(finalHeight - settledHeight) <= 1f)
    }

    /** Removing most of a long draft restores the compact action layout without a manual resize. */
    @Test
    fun deletingAnAutomaticLongDraftBackToOneLineRestoresCompactControls() {
        val draft = longDraft()
        render(draft)
        resizeHandle().assertExists()

        composeRule.onNodeWithText(draft).performTextReplacement("Short draft")
        composeRule.waitForIdle()

        resizeHandle().assertIsDisplayed()
    }

    /** The longer automatic draft uses the new allowance without consuming the reading viewport. */
    @Test
    fun automaticGrowthAddsCapacityWhilePreservingTheReadingViewport() {
        render((1..40).joinToString("\n") { "Draft line $it" })

        val height =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height
        // The old half-viewport ceiling was below 360px in this fixture.
        assertTrue("a long draft should use the additional automatic lines", height > 360f)
        assertTrue("automatic growth should leave a reading area", height <= 720f * 0.7f)
    }

    /** An upward drag keeps its selected larger height. */
    @Test
    fun upwardDragRetainsItsChosenLargerHeight() {
        render(longDraft())
        val initialBounds = composerBounds()
        val initialHeight = initialBounds.height

        composeRule
            .onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG, useUnmergedTree = true)
            .performTouchInput {
                val start = center
                swipe(start, Offset(start.x, start.y - 96f), durationMillis = 320)
            }
        composeRule.waitForIdle()

        val draggedHeight =
            composeRule
                .onNodeWithTag(TAG)
                .fetchSemanticsNode()
                .boundsInRoot.height
        assertTrue("upward drag should grow the composer", draggedHeight > initialHeight + 64f)
        assertResizeHandleToggleLabel(R.string.composer_expand_full_screen)
        assertComposerBottom(initialBounds.bottom)
        composeRule.onNodeWithText(longDraft()).assertExists()
    }

    /** A downward drag can shrink beneath a long draft's content-driven height. */
    @Test
    fun downwardDragCanReachOneEditorLineBelowTheContentHeight() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        render(draft)
        val automaticBounds = composerBounds()

        resizeGesture().performTouchInput {
            val start = center
            swipe(start, Offset(start.x, start.y + 220f), durationMillis = 320)
        }
        composeRule.waitForIdle()

        val manualBounds = composerBounds()
        assertTrue("manual can shrink below the content height", manualBounds.height < automaticBounds.height - 150f)
        assertResizeHandleToggleLabel(R.string.composer_expand_full_screen)
        assertTrue(
            "manual resize must preserve the anchored bottom edge",
            abs(manualBounds.bottom - automaticBounds.bottom) <= 1f,
        )
        composeRule.onNodeWithText(draft).assertExists()
    }

    /** Shrunk long draft can scroll back toward its first line. */
    @Test
    fun shrunkLongDraftCanScrollBackTowardItsFirstLine() {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        prepareShrunkDraftAtEnd(draft)

        val before = editorScrollValue()
        assertTrue("the shrunk editor should sit at a nonzero end offset, was $before", before > 0f)

        pillSurface().performTouchInput {
            swipe(
                start = Offset(center.x, height * 0.35f),
                end = Offset(center.x, height * 0.8f),
                durationMillis = 320,
            )
        }
        composeRule.waitForIdle()

        val after = editorScrollValue()
        assertTrue("a downward swipe must reveal earlier draft text: before=$before after=$after", after < before)
    }
}
