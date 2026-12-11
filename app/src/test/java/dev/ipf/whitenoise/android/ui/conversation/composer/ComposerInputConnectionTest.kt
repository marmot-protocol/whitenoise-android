package dev.ipf.whitenoise.android.ui.conversation.composer

import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Queries follow accepted edits without waiting for Compose's input-session snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerInputConnectionTest {
    private val target = RecordingConnection()
    private var accepted = TextFieldValue("First mispelled", TextRange(15))
    private val origin = ComposerImeSelection { accepted }
    private val input = ComposerInputConnection(target, origin)

    /** Only the keyboard batch's unchanged-text range receives mention expansion. */
    @Test
    fun keyboardSelectionKeepsItsAnchorAndDoesNotLeakIntoOtherEdits() {
        val mention = "@npub1" + "q".repeat(58)
        val prefix = "😀 "
        val text = "$prefix$mention $mention after"
        val secondMention = prefix.length + mention.length + 1
        val anchor = secondMention + mention.length + 1
        accepted = TextFieldValue(text, TextRange(anchor))

        fun accept(
            start: Int,
            expectedStart: Int,
        ) {
            val proposal = TextFieldValue(text, TextRange(start, anchor))
            assertEquals(proposal, origin.project(proposal, highlightMentionChips = true))
            origin.dispatch(proposal.selection) {
                assertEquals(proposal, origin.project(proposal, highlightMentionChips = false))
                val projected = origin.project(proposal, highlightMentionChips = true)
                assertEquals(TextRange(expectedStart, anchor), projected.selection)
                val changed = proposal.copy(text = "Changed $text")
                assertEquals(changed, origin.project(changed, highlightMentionChips = true))
                true
            }
            accepted = proposal.copy(selection = TextRange(expectedStart, anchor))
        }
        accept(secondMention + mention.lastIndex, secondMention)
        accept(prefix.length + 2, prefix.length)
        accept(secondMention + 5, secondMention)
        accept(anchor, anchor)
        val reversed = TextFieldValue(text, TextRange(anchor, secondMention + 1))
        origin.dispatch(reversed.selection) {
            val projected = origin.project(reversed, highlightMentionChips = true)
            assertEquals(TextRange(anchor, secondMention), projected.selection)
            val composing = reversed.copy(composition = TextRange(anchor, text.length))
            assertEquals(composing, origin.project(composing, highlightMentionChips = true))
            accepted = accepted.copy(composition = composing.composition)
            assertEquals(reversed, origin.project(reversed, highlightMentionChips = true))
            true
        }
    }

    /** Forward keyboard selection expands across mentions and releases them cleanly when reversed. */
    @Test
    fun forwardKeyboardSelectionExpandsAndReversesAcrossAdjacentMentions() {
        val mention = "@npub1" + "q".repeat(58)
        val text = "hi $mention $mention end"
        val firstStart = 3
        val firstEnd = firstStart + mention.length
        val secondStart = firstEnd + 1
        val secondEnd = secondStart + mention.length
        accepted = TextFieldValue(text, TextRange(firstStart))

        fun acceptForward(
            proposedEnd: Int,
            expectedEnd: Int,
        ) {
            val proposal = TextFieldValue(text, TextRange(firstStart, proposedEnd))
            origin.dispatch(proposal.selection) {
                val projected = origin.project(proposal, highlightMentionChips = true)
                assertEquals(TextRange(firstStart, expectedEnd), projected.selection)
                true
            }
            accepted = proposal.copy(selection = TextRange(firstStart, expectedEnd))
        }

        acceptForward(firstStart + 1, firstEnd)
        acceptForward(secondStart + 2, secondEnd)
        acceptForward(firstEnd + 1, firstEnd + 1)
        acceptForward(firstStart + 5, firstEnd)
        acceptForward(firstStart, firstStart)
    }

    /** Collapsed keyboard cursor steps (e.g. spacebar cursor drag) cross mentions without oscillating. */
    @Test
    fun collapsedKeyboardCaretStepsAcrossMentionsInBothDirections() {
        val mention = "@npub1" + "q".repeat(58)
        val text = "before $mention after"
        val chipStart = "before ".length
        val chipEnd = chipStart + mention.length

        fun stepTo(
            requestedOffset: Int,
            expectedOffset: Int,
        ) {
            val proposal = TextFieldValue(text, TextRange(requestedOffset))
            origin.dispatch(proposal.selection) {
                val projected = origin.project(proposal, highlightMentionChips = true)
                assertEquals(TextRange(expectedOffset), projected.selection)
                accepted = projected
                true
            }
        }

        // Consecutive rightward absolute drag steps stay on the right edge, repeat stably, and reverse cleanly.
        accepted = TextFieldValue(text, TextRange(chipStart))
        stepTo(chipStart + 1, chipEnd)
        stepTo(chipStart + 2, chipEnd)
        stepTo(chipStart + 3, chipEnd)
        stepTo(chipStart + 3, chipEnd)
        stepTo(chipStart + 2, chipStart)
        stepTo(chipStart + 1, chipStart)

        // Consecutive leftward absolute drag steps stay on the left edge and reverse cleanly.
        accepted = TextFieldValue(text, TextRange(chipEnd))
        stepTo(chipEnd - 1, chipStart)
        stepTo(chipEnd - 2, chipStart)
        stepTo(chipEnd - 2, chipStart)
        stepTo(chipEnd - 1, chipEnd)

        // IMEs that resync to the reported caret can immediately reverse from the projected edge.
        accepted = TextFieldValue(text, TextRange(chipStart))
        stepTo(chipStart + 1, chipEnd)
        stepTo(chipEnd - 1, chipStart)
        stepTo(chipStart + 1, chipEnd)
        stepTo(chipEnd - 1, chipStart)

        // Non-keyboard (touch) moves are never altered by keyboard projection and clear drag history.
        val touchProposal = TextFieldValue(text, TextRange(chipEnd - 1))
        assertEquals(touchProposal, origin.project(touchProposal, highlightMentionChips = true))
    }

    /** Monotonic stale-absolute cursor drags stay latched across skipped offsets in both directions. */
    @Test
    fun collapsedKeyboardCaretSkippedOffsetsStayMonotonicInBothDirections() {
        val mention = "@npub1" + "q".repeat(58)
        val text = "before $mention after"
        val chipStart = "before ".length
        val chipEnd = chipStart + mention.length

        fun stepTo(
            requestedOffset: Int,
            expectedOffset: Int,
        ) {
            val proposal = TextFieldValue(text, TextRange(requestedOffset))
            origin.dispatch(proposal.selection) {
                val projected = origin.project(proposal, highlightMentionChips = true)
                assertEquals(TextRange(expectedOffset), projected.selection)
                accepted = projected
                true
            }
        }

        // Rightward drag stepping up to chipEnd - 3 then skipping directly to chipEnd - 1 and chipEnd.
        accepted = TextFieldValue(text, TextRange(chipStart))
        for (offset in (chipStart + 1)..(chipEnd - 3)) {
            stepTo(offset, chipEnd)
        }
        stepTo(chipEnd - 1, chipEnd)
        stepTo(chipEnd, chipEnd)

        // Mirrored leftward drag stepping down to chipStart + 3 then skipping directly to chipStart + 1 and chipStart.
        accepted = TextFieldValue(text, TextRange(chipEnd))
        for (offset in (chipEnd - 1) downTo (chipStart + 3)) {
            stepTo(offset, chipStart)
        }
        stepTo(chipStart + 1, chipStart)
        stepTo(chipStart, chipStart)

        // Two-drag sequence: short rightward stale drag latches, user lifts, new leftward drag from chipEnd reverses.
        accepted = TextFieldValue(text, TextRange(chipStart))
        stepTo(chipStart + 1, chipEnd)
        stepTo(chipStart + 2, chipEnd)
        stepTo(chipStart + 3, chipEnd)
        stepTo(chipEnd - 1, chipStart)
    }

    /** Stepping a range edge back one character from a mention's far edge releases the mention in both directions. */
    @Test
    fun keyboardSelectionRetreatingByOneStepReleasesMentionInBothDirections() {
        val mention = "@npub1" + "q".repeat(58)
        val text = "hi $mention end"
        val chipStart = 3
        val chipEnd = chipStart + mention.length

        // Forward selection covers mention, then retreats one character left to release it.
        accepted = TextFieldValue(text, TextRange(0, chipEnd))
        val forwardRetreat = TextFieldValue(text, TextRange(0, chipEnd - 1))
        origin.dispatch(forwardRetreat.selection) {
            assertEquals(
                TextRange(0, chipStart),
                origin.project(forwardRetreat, highlightMentionChips = true).selection,
            )
            true
        }

        // Backward selection covers mention, then retreats one character right to release it.
        accepted = TextFieldValue(text, TextRange(text.length, chipStart))
        val backwardRetreat = TextFieldValue(text, TextRange(text.length, chipStart + 1))
        origin.dispatch(backwardRetreat.selection) {
            assertEquals(
                TextRange(text.length, chipEnd),
                origin.project(backwardRetreat, highlightMentionChips = true).selection,
            )
            true
        }
    }

    /** Direct crossing of the moving selection edge across a stationary anchor still expands mentions. */
    @Test
    fun keyboardSelectionCrossingStationaryAnchorExpandsInBothDirections() {
        val mention = "@npub1" + "q".repeat(58)
        val text = "hi $mention $mention end"
        val firstStart = 3
        val firstEnd = firstStart + mention.length
        val secondStart = firstEnd + 1
        val secondEnd = secondStart + mention.length
        accepted = TextFieldValue(text, TextRange(secondStart))

        // Backward into first mention, then directly cross anchor (secondStart) forward into second mention.
        val backward = TextFieldValue(text, TextRange(secondStart, firstEnd - 2))
        origin.dispatch(backward.selection) {
            accepted = origin.project(backward, highlightMentionChips = true)
            assertEquals(TextRange(secondStart, firstStart), accepted.selection)
            true
        }
        val crossedForward = TextFieldValue(text, TextRange(secondStart, secondStart + 1))
        origin.dispatch(crossedForward.selection) {
            accepted = origin.project(crossedForward, highlightMentionChips = true)
            assertEquals(TextRange(secondStart, secondEnd), accepted.selection)
            true
        }
        // Cross back from forward selection directly into the first mention without an intermediate collapse.
        val crossedBackward = TextFieldValue(text, TextRange(firstEnd - 1, secondStart))
        origin.dispatch(crossedBackward.selection) {
            accepted = origin.project(crossedBackward, highlightMentionChips = true)
            assertEquals(TextRange(firstStart, secondStart), accepted.selection)
            true
        }
    }

    /** Closing during a nested batch clears pending batch state so stray endBatchEdit calls stay safe. */
    @Test
    fun closeConnectionDuringNestedBatchClearsDepthAndPendingSelection() {
        input.beginBatchEdit()
        input.beginBatchEdit()
        input.setSelection(1, 5)
        input.closeConnection()
        assertEquals(false, input.setSelection(1, 5))
        input.endBatchEdit()
        input.endBatchEdit()
    }

    /** Out-of-bounds keyboard selection endpoints clamped by Compose still expand mentions cleanly. */
    @Test
    fun boundedKeyboardSelectionRequestStillExpandsMention() {
        val mention = "@npub1" + "q".repeat(58)
        val text = "hi $mention "
        val chipStart = 3
        accepted = TextFieldValue(text, TextRange(text.length))
        val proposal = TextFieldValue(text, TextRange(chipStart + 4, text.length))
        origin.dispatch(TextRange(chipStart + 4, text.length + 10)) {
            assertEquals(
                TextRange(chipStart, text.length),
                origin.project(proposal, highlightMentionChips = true).selection,
            )
            true
        }
    }

    @Test
    fun queriesObserveAcceptedHardwareDeletionWithoutAFrame() {
        accepted = TextFieldValue("First mispelle", TextRange(14))
        assertEquals("First mispelle", input.getTextBeforeCursor(40, InputConnection.GET_TEXT_WITH_STYLES))
        assertEquals("", input.getTextAfterCursor(40, 0))
        assertNull(input.getSelectedText(0))
        assertEquals(6, input.getTextBeforeCursor(40, 0).toString().lastIndexOf(' ') + 1)
    }

    @Test
    @Config(sdk = [30])
    fun minimumSupportedAndroidQueriesUseAcceptedValue() {
        accepted = TextFieldValue("First mispelle", TextRange(14))
        assertEquals("First mispelle", input.getTextBeforeCursor(40, 0))
        assertEquals("", input.getTextAfterCursor(40, 0))
        assertNull(input.getSelectedText(0))
        assertEquals(accepted.text, checkNotNull(input.getExtractedText(ExtractedTextRequest(), 0)).text)
        input.closeConnection()
        assertNull(input.getTextBeforeCursor(40, 0))
    }

    @Test
    fun reversedSelectionAndBoundedSurroundingTextKeepOriginalOffsets() {
        accepted = TextFieldValue("alpha beta gamma", TextRange(10, 6))
        assertEquals("ha ", input.getTextBeforeCursor(3, 0))
        assertEquals(" g", input.getTextAfterCursor(2, 0))
        assertEquals("beta", input.getSelectedText(0))
        val surrounding = checkNotNull(input.getSurroundingText(3, 2, 0))
        assertEquals("ha beta g", surrounding.text)
        assertEquals(3, surrounding.selectionStart)
        assertEquals(7, surrounding.selectionEnd)
        assertEquals(3, surrounding.offset)
    }

    @Test
    fun supplementaryCharactersKeepUtf16QueryAndSelectionOffsets() {
        accepted = TextFieldValue("a😀b", TextRange(3))
        assertEquals("😀", input.getTextBeforeCursor(2, 0))
        assertEquals("b", input.getTextAfterCursor(1, 0))
        val surrounding = checkNotNull(input.getSurroundingText(2, 1, 0))
        assertEquals("😀b", surrounding.text)
        assertEquals(2, surrounding.selectionStart)
        assertEquals(1, surrounding.offset)
    }

    @Test
    fun extractedTextReadsAcceptedOwnerAndPreservesMonitorRegistration() {
        val request = ExtractedTextRequest()
        accepted = TextFieldValue("first\nsecond", TextRange(12, 6))
        val result = checkNotNull(input.getExtractedText(request, InputConnection.GET_EXTRACTED_TEXT_MONITOR))
        assertEquals(accepted.text, result.text)
        assertEquals(6, result.selectionStart)
        assertEquals(12, result.selectionEnd)
        assertEquals(0, result.startOffset)
        assertEquals(-1, result.partialStartOffset)
        assertEquals(0, result.flags)
        assertEquals(request, target.extractRequest)
        assertEquals(InputConnection.GET_EXTRACTED_TEXT_MONITOR, target.extractFlags)
    }

    @Test
    fun editorStillOwnsCommandsAndBatchBoundaries() {
        input.beginBatchEdit()
        input.deleteSurroundingText(1, 0)
        input.setComposingRegion(6, 14)
        input.setComposingText("mispell", 1)
        input.endBatchEdit()
        assertEquals(
            listOf("begin", "delete:1,0", "region:6,14", "compose:mispell,1", "end"),
            target.calls,
        )
        assertEquals("First mispelled", accepted.text)
    }

    @Test
    fun closedConnectionCannotReadAReplacementDraftOwner() {
        input.closeConnection()
        accepted = TextFieldValue("replacement draft", TextRange(17))
        assertNull(input.getTextBeforeCursor(100, 0))
        assertNull(input.getTextAfterCursor(100, 0))
        assertNull(input.getSelectedText(0))
        assertNull(input.getSurroundingText(100, 100, 0))
        assertNull(input.getExtractedText(ExtractedTextRequest(), 0))
        assertEquals(listOf("close"), target.calls)
    }

    private class RecordingConnection : BaseInputConnection(View(RuntimeEnvironment.getApplication()), false) {
        val calls = mutableListOf<String>()
        var extractRequest: ExtractedTextRequest? = null
        var extractFlags = 0

        override fun getTextBeforeCursor(
            length: Int,
            flags: Int,
        ): CharSequence = "First mispelled"

        override fun getExtractedText(
            request: ExtractedTextRequest?,
            flags: Int,
        ): ExtractedText {
            extractRequest = request
            extractFlags = flags
            return ExtractedText()
        }

        override fun beginBatchEdit(): Boolean {
            calls += "begin"
            return true
        }

        override fun deleteSurroundingText(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean {
            calls += "delete:$beforeLength,$afterLength"
            return true
        }

        override fun setComposingRegion(
            start: Int,
            end: Int,
        ): Boolean {
            calls += "region:$start,$end"
            return true
        }

        override fun setComposingText(
            text: CharSequence?,
            newCursorPosition: Int,
        ): Boolean {
            calls += "compose:$text,$newCursorPosition"
            return true
        }

        override fun endBatchEdit(): Boolean {
            calls += "end"
            return false
        }

        override fun closeConnection() {
            calls += "close"
        }
    }
}
