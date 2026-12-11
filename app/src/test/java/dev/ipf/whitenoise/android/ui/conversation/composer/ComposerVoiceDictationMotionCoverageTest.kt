package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.navigation.FloatingControlGap
import dev.ipf.whitenoise.android.ui.navigation.floatingControlGapPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Guards the motion, hot-path, and reduced-motion invariants across the composer, voice recording,
 * suggestion palette, and floating dictation surfaces.
 */
class ComposerVoiceDictationMotionCoverageTest {
    /** Horizontal inset progress stays inline while clearing icons, then glides continuously without a 1-frame jump. */
    @Test fun horizontalInsetProgressGlidesContinuouslyAcrossSingleAndMultilineDrafts() {
        for (allocatedHeight in listOf(24, 48)) {
            var previous = 0f
            var sawIntermediate = false
            for (step in 0..100) {
                val p = step / 100f
                val horizontal =
                    composerHorizontalInsetProgress(
                        editingProgress = p,
                        allocatedHeightPx = allocatedHeight,
                        lineHeightPx = 24,
                        topInsetPx = 12,
                        compactBottomInsetPx = 12,
                        expandedBottomInsetPx = 48,
                        extraControlsHeightPx = 0,
                        actionRowHeightPx = 48,
                    )
                assertTrue("horizontal progress must be non-decreasing at p=$p", horizontal >= previous)
                assertTrue(
                    "horizontal progress must not jump >0.25 in one 1% step (allocated=$allocatedHeight, p=$p)",
                    horizontal - previous <= 0.25f,
                )
                if (horizontal in 0.05f..0.95f) sawIntermediate = true
                previous = horizontal
            }
            assertTrue("expected smooth intermediate values for allocated=$allocatedHeight", sawIntermediate)
            assertEquals(1f, previous, 0.001f)
        }
    }

    /** Direct `/` opening stays clear over inline icons, then fades in monotonically at top-left. */
    @Test fun directSlashRevealAlphaStaysClearOverToolbarThenRampsSmoothlyToOpaque() {
        assertEquals(0f, composerDirectSlashRevealAlpha(0f), 0.0001f)
        assertEquals(0f, composerDirectSlashRevealAlpha(0.45f), 0.0001f)
        var previous = 0f
        var sawMid = false
        for (step in 45..100) {
            val alpha = composerDirectSlashRevealAlpha(step / 100f)
            assertTrue("reveal alpha must be non-decreasing at step=$step", alpha >= previous)
            if (alpha in 0.1f..0.9f) sawMid = true
            previous = alpha
        }
        assertTrue("reveal alpha must ramp smoothly through intermediate values", sawMid)
        assertEquals(1f, composerDirectSlashRevealAlpha(0.9f), 0.0001f)
        assertEquals(1f, composerDirectSlashRevealAlpha(1f), 0.0001f)
    }

    /** Direct `/` latch activates only when expanding into the editing row and clears in compact or settled states. */
    @Test fun directSlashRevealLatchGuardsCompactHeightAndClearsOnSettleOrEmpty() {
        assertFalse(
            "compact-height composer must never latch direct reveal because editingProgress stays 0",
            nextDirectSlashRevealLatch(false, "", "/", editingLayout = false, editingProgress = 0f),
        )
        assertTrue(
            "expanding from empty 1-row into / latches direct top-left reveal",
            nextDirectSlashRevealLatch(false, "", "/", editingLayout = true, editingProgress = 0f),
        )
        assertTrue(
            "typing further characters mid-expansion keeps the latch until settled",
            nextDirectSlashRevealLatch(true, "/", "/c", editingLayout = true, editingProgress = 0.5f),
        )
        assertFalse(
            "settling at editingProgress = 1 clears the latch",
            nextDirectSlashRevealLatch(true, "/c", "/c", editingLayout = true, editingProgress = 1f),
        )
        assertFalse(
            "clearing the draft resets the latch",
            nextDirectSlashRevealLatch(true, "/", "", editingLayout = true, editingProgress = 0.3f),
        )
        assertFalse(
            "falling back to compact height mid-expansion clears the latch",
            nextDirectSlashRevealLatch(true, "/", "/", editingLayout = false, editingProgress = 0.3f),
        )
    }

    /** Pending `/` keyboard reservation predicts bounded IME height on Frame 1 and yields once IME target arrives. */
    @Test fun pendingCommandsImeInsetReservesBoundedKeyboardHeightUntilTargetArrives() {
        val pending =
            composerPendingCommandsImeInset(
                commandsImePending = true,
                targetImePaneHeight = 0.dp,
                expectedKeyboardHeight = 300.dp,
                boundedHeight = 780.dp,
            )
        assertEquals(300.dp, pending)

        val shortWindow =
            composerPendingCommandsImeInset(
                commandsImePending = true,
                targetImePaneHeight = 0.dp,
                expectedKeyboardHeight = 320.dp,
                boundedHeight = 520.dp,
            )
        assertEquals(40.dp, shortWindow)

        val compactWindow =
            composerPendingCommandsImeInset(
                commandsImePending = true,
                targetImePaneHeight = 0.dp,
                expectedKeyboardHeight = 280.dp,
                boundedHeight = 480.dp,
            )
        assertEquals(0.dp, compactWindow)

        val arrived =
            composerPendingCommandsImeInset(
                commandsImePending = true,
                targetImePaneHeight = 290.dp,
                expectedKeyboardHeight = 300.dp,
                boundedHeight = 780.dp,
            )
        assertEquals(0.dp, arrived)

        val insetWithoutImePadding =
            composerBottomInsetWithPendingCommandsIme(
                appliesImePadding = false,
                imeTargetBottom = 0.dp,
                navigationBottom = 24.dp,
                commandsImePending = true,
                targetImePaneHeight = 0.dp,
                expectedKeyboardHeight = 300.dp,
                boundedHeight = 780.dp,
            )
        assertEquals(24.dp, insetWithoutImePadding)
    }

    /** Tapping `/` returns true when opening the palette and false when toggling closed over text. */
    @Test fun commandsShortcutDistinguishesOpeningFromTogglingClosed() {
        val state = ComposerAgentCommandState()
        var applied: TextFieldValue? = null
        assertTrue(state.onShortcut(TextFieldValue("")) { applied = it })
        assertEquals(TextFieldValue("/", TextRange(1)), applied)

        val existing = TextFieldValue("hello", TextRange(5))
        assertTrue(state.onShortcut(existing) { error("must not edit existing text") })
        assertEquals("hello", state.openedOver)
        state.listOpen = true
        assertFalse(state.onShortcut(existing) { error("must not edit existing text") })
        assertEquals(null, state.openedOver)
    }

    /** `opensOnShortcut` agrees with `onShortcut`'s return value across empty, bare-slash, and non-empty drafts. */
    @Test fun opensOnShortcutMatchesOnShortcutReturnValueAcrossDraftStates() {
        fun assertCase(
            label: String,
            field: TextFieldValue,
            listOpen: Boolean,
            expectedOpening: Boolean,
        ) {
            val state = ComposerAgentCommandState().apply { this.listOpen = listOpen }
            val predicted = state.opensOnShortcut(field)
            val actual = state.onShortcut(field) {}
            assertEquals("expected opening mismatch for $label", expectedOpening, predicted)
            assertEquals("opensOnShortcut must match onShortcut for $label", predicted, actual)
        }

        assertCase("empty draft with list closed", TextFieldValue(""), listOpen = false, expectedOpening = true)
        assertCase("empty draft with list open", TextFieldValue(""), listOpen = true, expectedOpening = true)
        assertCase(
            "bare / with list open",
            TextFieldValue("/", TextRange(1)),
            listOpen = true,
            expectedOpening = false,
        )
        assertCase(
            "other text with list open",
            TextFieldValue("hello", TextRange(5)),
            listOpen = true,
            expectedOpening = false,
        )
        assertCase(
            "text with list closed",
            TextFieldValue("hello", TextRange(5)),
            listOpen = false,
            expectedOpening = true,
        )
    }

    /** Deadband settle, drag cancellation, and mid-toggle drag starts all animate from live height. */
    @Test fun composerHeightDragInterruptionAndDeadbandSettleAnimateSmoothly() {
        val interrupted =
            dragStartComposerExpansion(
                current = ComposerExpansionState(ComposerExpansionMode.FullScreen),
                visibleHeightPx = 320f,
                transitionActive = true,
            )
        assertEquals(ComposerExpansionState(ComposerExpansionMode.Manual, 320f), interrupted)

        val (settled, targetPx) =
            settleComposerHeightWithTarget(
                dragState = ComposerExpansionState(ComposerExpansionMode.Manual, 110f),
                current = ComposerExpansionState(ComposerExpansionMode.Automatic),
                automaticHeightPx = 96f,
                minimumManualHeightPx = 96f,
                maximumHeightPx = 600f,
                deadbandPx = 24f,
            )
        assertEquals(ComposerExpansionState(ComposerExpansionMode.Automatic), settled)
        assertEquals(96f, targetPx, 0.01f)
        assertTrue(
            "deadband return to same mode must still animate when visible differs from target",
            shouldAnimateComposerHeightTransition(
                stateChanged = false,
                visibleHeightPx = 110f,
                targetHeightPx = targetPx,
            ),
        )
        assertFalse(
            "tiny sub-pixel difference should not trigger a transition",
            shouldAnimateComposerHeightTransition(
                stateChanged = false,
                visibleHeightPx = 96.4f,
                targetHeightPx = 96f,
            ),
        )
    }

    /** Floating dictation control gap scales continuously below 24dp and keeps full FloatingControlGap at >= 24dp. */
    @Test fun floatingControlGapScalesSmoothlyToZeroWithoutFinalStepJump() {
        val density = Density(1f)
        with(density) {
            assertEquals(0, floatingControlGapPx(0))
            assertTrue(floatingControlGapPx(1) <= 1)
            assertEquals(4, floatingControlGapPx(12))
            assertEquals(FloatingControlGap.roundToPx(), floatingControlGapPx(24))
            assertEquals(FloatingControlGap.roundToPx(), floatingControlGapPx(40))
            assertEquals(FloatingControlGap.roundToPx(), floatingControlGapPx(48))
        }
    }

    /** Synchronous Frame-0 exits, GraphicsLayer capture, and token guards keep motion gap-free. */
    @Test fun motionOwnersPreserveSynchronousExitHotPathAndReducedMotionContracts() {
        val accessory = source("ui/conversation/composer/ComposerAccessoryEntrance.kt")
        assertTrue("reply exit must use rememberGraphicsLayer", "rememberGraphicsLayer()" in accessory)
        assertTrue("reply exit must guard clear with token", "clearIfCurrent(" in accessory)
        assertFalse("reply exit must not use Picture double-draw", "android.graphics.Picture" in accessory)

        val dictationExit = source("ui/navigation/DictationControlExit.kt").functionBody("DictationControlExit")
        assertTrue(
            "entrance must start collapsed at 1f synchronously",
            "remember(entering) { Animatable(1f) }" in dictationExit,
        )
        assertTrue(
            "2nd+ exits must start at 0f synchronously",
            "remember(exiting) { Animatable(0f) }" in dictationExit,
        )

        val anchor = source("ui/navigation/FloatingDictationAnchor.kt")
        assertTrue("footer token must key only on anchor", "val token = remember(anchor) { Any() }" in anchor)
        assertTrue("capsule settle must reset when bubble is absent", "settle.reset()" in anchor)
        assertTrue("capsule settle must be read inside placeWithLayer", "val glide = settle.painted.value" in anchor)

        val pills = source("ui/conversation/composer/ComposerPills.kt")
        assertFalse(
            "ComposerPill must not read dictationControlWidthState in composition",
            "val dictationControlWidth by dictationControlWidthState" in pills,
        )

        val dictationControls = source("ui/conversation/composer/ConversationDictationControls.kt")
        assertFalse(
            "ConversationDictationCompactActions must not read animated width in composition",
            "val width by animateDpAsState" in dictationControls,
        )
        val listening = source("ui/conversation/composer/ConversationDictationListening.kt")
        val indicator = listening.functionBody("ConversationDictationListeningIndicator")
        assertTrue(
            "listening indicator must honor system animations",
            "rememberSystemAnimationsEnabled()" in indicator,
        )

        val slotLayout = source("ui/conversation/composer/ComposerToolbarSlotLayout.kt")
        assertTrue("slot snapTo must launch UNDISPATCHED", "CoroutineStart.UNDISPATCHED" in slotLayout)
        assertTrue("toolbar slot height must cover active glides", "glidingBottom" in slotLayout)
    }

    /** Composer voice review gating, suggestion reveal, and emoji pane handoff stay glitch-free. */
    @Test fun composerAndSuggestionMotionPreserveHotPathContracts() {
        val composerBar = source("ui/conversation/composer/ComposerBar.kt")
        assertTrue(
            "composer must gate chrome on active voice review slot",
            "val voiceReviewActive = voiceReviewSlot != null" in composerBar,
        )

        val draftContent = source("ui/conversation/composer/ComposerDraftContent.kt")
        assertTrue(
            "suggestions must animate through ComposerSuggestionReveal",
            "ComposerSuggestionReveal(" in draftContent,
        )
        val suggestionsMotion = source("ui/conversation/composer/ComposerSuggestionsMotion.kt")
        assertTrue("suggestion exit must guard clear with token", "clearIfCurrent(" in suggestionsMotion)
        val emojiPaneHeight = source("ui/conversation/composer/ComposerEmojiPaneHeight.kt")
        assertTrue(
            "emoji pane handoff must snap to 0dp when keyboard already covers it",
            "currentImePaneHeight() >= heightAnim.value" in emojiPaneHeight,
        )
    }

    /** Deferred `/` open cancels cleanly on Back, dismiss(), close(), and draft edits so `/` is never inserted. */
    @Test fun deferredCommandsOpenCancelsOnBackDismissCloseAndDraftChange() {
        val empty = TextFieldValue("")
        val state = ComposerAgentCommandState()

        val dismissToken = state.beginPendingOpen(empty)
        assertTrue(state.pendingOpen)
        assertTrue("dismiss() must cancel a pending deferred open", state.dismiss(empty))
        assertFalse(state.pendingOpen)
        assertNull(state.consumePendingOpen(dismissToken, empty))

        val closeToken = state.beginPendingOpen(empty)
        state.close()
        assertFalse(state.pendingOpen)
        assertNull(state.consumePendingOpen(closeToken, empty))

        val editToken = state.beginPendingOpen(empty)
        state.syncDraft("a")
        assertFalse(state.pendingOpen)
        assertNull(state.consumePendingOpen(editToken, TextFieldValue("a", TextRange(1))))

        val backToken = state.beginPendingOpen(empty)
        var clearedImePending = false
        var dismissedComposer = false
        handleComposerPreImeBack(
            closePopup = null,
            agentCommandState = state,
            draft = empty,
            clearCommandsImePending = { clearedImePending = true },
            dismissComposer = { dismissedComposer = true },
        )
        assertFalse(state.pendingOpen)
        assertTrue(clearedImePending)
        assertTrue(dismissedComposer)
        assertNull(state.consumePendingOpen(backToken, empty))
        assertTrue(
            composerCommandsSuppressed(
                editing = false,
                voicePhase = VoiceComposerPhase.Idle,
                emojiPickerOpen = false,
                attachmentSheetOpen = false,
                dismissInProgress = true,
            ),
        )
    }

    /** Discarding voice clip A then starting and cancelling clip B must never resurrect clip A. */
    @Test fun discardedVoiceReviewNeverResurrectsAfterSubsequentRecordingCancel() {
        val clipA = VoiceReviewClip(File("clip-a.m4a"), durationMs = 1_500L, key = "clip-a")
        val memory = VoiceReviewDepartureMemory()

        // Completed discard exit of A -> start B -> cancel B: A never reappears.
        memory.commit(clip = clipA, sending = false, departure = null)
        val departingA = checkNotNull(memory.nextDeparture(clip = null, recording = false, animationsEnabled = true))
        assertEquals(clipA, departingA.clip)
        memory.commit(clip = null, sending = false, departure = departingA)
        memory.retire(departingA)
        assertNull(memory.nextDeparture(clip = null, recording = true, animationsEnabled = true))
        memory.commit(clip = null, sending = false, departure = null)
        assertNull(
            "cancelling recording B must not resurrect discarded clip A",
            memory.nextDeparture(clip = null, recording = false, animationsEnabled = true),
        )

        // Mid-exit interruption: Discard A -> start B before A finishes exiting -> cancel B: A never reappears.
        memory.commit(clip = clipA, sending = false, departure = null)
        val midExitA = checkNotNull(memory.nextDeparture(clip = null, recording = false, animationsEnabled = true))
        memory.commit(clip = null, sending = false, departure = midExitA)
        assertNull(memory.nextDeparture(clip = null, recording = true, animationsEnabled = true))
        memory.commit(clip = null, sending = false, departure = null)
        assertTrue("starting recording B must retire mid-exit clip A", midExitA.retired)
        assertNull(
            "cancelling recording B after mid-exit interruption must not resurrect clip A",
            memory.nextDeparture(clip = null, recording = false, animationsEnabled = true),
        )

        // Direct record-again from A -> cancel B: A never reappears.
        memory.commit(clip = clipA, sending = false, departure = null)
        assertNull(memory.nextDeparture(clip = null, recording = true, animationsEnabled = true))
        memory.commit(clip = null, sending = false, departure = null)
        assertNull(memory.nextDeparture(clip = null, recording = false, animationsEnabled = true))
    }

    /** Voice review picks 1-row vs 2-row layout from settled available height rather than flipping mid-expansion. */
    @Test fun voiceReviewChoosesLayoutFromSettledHeightNotAnimatingPillHeight() {
        assertEquals(240.dp, resolveVoiceReviewSettledHeight(240.dp, geometryAvailableHeight = 300.dp))
        assertEquals(64.dp, resolveVoiceReviewSettledHeight(64.dp, geometryAvailableHeight = 300.dp))
        assertEquals(
            288.dp,
            resolveVoiceReviewSettledHeight(measuredMaxHeight = Dp.Unspecified, geometryAvailableHeight = 300.dp),
        )
        assertEquals(
            Dp.Unspecified,
            resolveVoiceReviewSettledHeight(Dp.Unspecified, geometryAvailableHeight = Dp.Unspecified),
        )

        // Portrait/regular viewport: animating 48dp -> 96dp keeps 2-row layout from Frame 0 without mid-expansion snap.
        for (live in listOf(48.dp, 56.dp, 72.dp, 95.dp, 96.dp, 140.dp)) {
            assertFalse(
                "2-row layout must stay selected across expansion at live=$live when settled=240dp",
                voiceReviewUsesCompactLayout(liveHeight = live, settledAvailableHeight = 240.dp),
            )
        }

        // Genuinely short compact/landscape viewport (< 96dp settled): keeps 1-row compact layout.
        assertTrue(voiceReviewUsesCompactLayout(liveHeight = 48.dp, settledAvailableHeight = 64.dp))
        assertTrue(voiceReviewUsesCompactLayout(liveHeight = 64.dp, settledAvailableHeight = 64.dp))

        // Direct callers without a settled override still follow their live container height.
        assertTrue(voiceReviewUsesCompactLayout(liveHeight = 64.dp, settledAvailableHeight = Dp.Unspecified))
        assertFalse(voiceReviewUsesCompactLayout(liveHeight = 96.dp, settledAvailableHeight = Dp.Unspecified))
    }

    /** Sanity check that cancelling a manual drag restores its exact clamped manual pixel height. */
    @Test fun restoreComposerHeightMatchesCurrentModeTarget() {
        val current = ComposerExpansionState(ComposerExpansionMode.Manual, 250f)
        val target =
            composerHeightPx(
                state = current,
                automaticHeightPx = 96f,
                minimumManualHeightPx = 96f,
                maximumHeightPx = 600f,
            )
        assertEquals(ComposerExpansionMode.Manual, current.mode)
        assertTrue(abs(target - 250f) < 0.01f)
    }

    private fun source(path: String): String = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")
}
