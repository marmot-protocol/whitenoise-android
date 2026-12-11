package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MentionComposerTest {
    // A canonical 63-char npub for chip/insertion assertions.
    private val aliceNpub = "npub1" + "q".repeat(58)
    private val bobNpub = "npub1" + "p".repeat(58)

    private val alice =
        MentionComposer.Candidate(
            accountIdHex = "aa".repeat(32),
            npub = aliceNpub,
            displayName = "Alice",
            nip05 = "alice@example.com",
        )
    private val bob =
        MentionComposer.Candidate(
            accountIdHex = "bb".repeat(32),
            npub = bobNpub,
            displayName = "Bob Roberts",
            nip05 = "bobby@relay.io",
        )
    private val candidates = listOf(alice, bob)

    /** The mention picker opens only for an at-sign that starts a word right before the caret. */
    @Test
    fun activeMentionQueryOpensOnlyForAWordStartAtBeforeTheCaret() {
        assertEquals(MentionComposer.ActiveQuery(start = 4, query = ""), MentionComposer.activeMentionQuery("hey @", 5))
        assertEquals(MentionComposer.ActiveQuery(start = 0, query = "al"), MentionComposer.activeMentionQuery("@al", 3))
        val chip = "@$aliceNpub"
        listOf(
            "whitespace before caret" to ("@al world" to 9),
            "email-like at inside a word" to ("foo@bar" to 7),
            "caret before the at" to ("a @bob" to 1),
            "caret at the end of a chip" to ("hey $chip" to "hey $chip".length),
            // The picker must not reopen mid-token inside an inserted chip.
            "just after @np" to ("hey $chip " to 7),
            "just after @n" to ("hey $chip " to 6),
            "deep inside the chip" to ("hey $chip " to 20),
            "right chip edge before trailing space" to ("hey $chip " to "hey $chip".length),
        ).forEach { (label, input) -> assertNull(label, MentionComposer.activeMentionQuery(input.first, input.second)) }
    }

    /** Mention filtering matches the name, the nip05 local part and the npub body, keeping input order. */
    @Test
    fun filterMatchesNameNip05LocalPartAndNpubBodyInInputOrder() {
        assertEquals(candidates, MentionComposer.filter("", candidates))
        assertEquals(listOf(bob, alice), MentionComposer.filter("", listOf(bob, alice)))
        val withAvatar = alice.copy(avatarUrl = "https://example.com/alice.png")
        assertEquals(listOf(withAvatar), MentionComposer.filter("alice", listOf(withAvatar)))
        mapOf(
            "rob" to listOf(bob),
            "ALI" to listOf(alice),
            // nip05 local part "bobby" matches by prefix; its domain never matches.
            "bob" to listOf(bob),
            "example" to emptyList(),
            "qqqq" to listOf(alice),
            "pppp" to listOf(bob),
        ).forEach { (query, expected) -> assertEquals(query, expected, MentionComposer.filter(query, candidates)) }
    }

    @Test
    fun filtersByDisplayNameUsingLocaleRootCaseFolding() =
        withDefaultLocale(Locale.forLanguageTag("tr")) {
            val candidate = MentionComposer.Candidate("cc".repeat(32), "npub1" + "c".repeat(58), "INDIGO", null)
            assertEquals(listOf(candidate), MentionComposer.filter("i", listOf(candidate)))
        }

    // --- insertMention ------------------------------------------------------

    @Test
    fun insertReplacesQueryWithChipAndTrailingSpace() {
        val text = "hey @al"
        val active = MentionComposer.activeMentionQuery(text, text.length)!!
        val result = MentionComposer.insertMention(text, active, alice)
        assertEquals("hey @$aliceNpub ", result.text)
        // Caret lands just past the trailing space.
        assertEquals(result.text.length, result.selection)
    }

    @Test
    fun insertMidSentenceDoesNotDoubleSpace() {
        val text = "hi @al there"
        // Caret sits right after "@al" (offset 6).
        val active = MentionComposer.activeMentionQuery(text, caret = 6)!!
        val result = MentionComposer.insertMention(text, active, alice)
        // Existing space before "there" is reused — no double space.
        assertEquals("hi @$aliceNpub there", result.text)
        assertEquals(("hi @$aliceNpub").length, result.selection)
    }

    @Test
    fun insertFromBareAt() {
        val text = "@"
        val active = MentionComposer.activeMentionQuery(text, 1)!!
        val result = MentionComposer.insertMention(text, active, bob)
        assertEquals("@$bobNpub ", result.text)
    }

    @Test
    fun insertClampsAStaleQueryBeyondTheCurrentText() {
        val result =
            MentionComposer.insertMention(
                text = "short",
                active = MentionComposer.ActiveQuery(start = 99, query = "alice"),
                candidate = alice,
            )
        assertEquals("short@$aliceNpub ", result.text)
        assertEquals(result.text.length, result.selection)
    }

    @Test
    fun insertClampsAQueryWhoseEndExceedsTheCurrentText() {
        val result =
            MentionComposer.insertMention(
                text = "say @a",
                active = MentionComposer.ActiveQuery(start = 4, query = "alice"),
                candidate = alice,
            )
        assertEquals("say @$aliceNpub ", result.text)
        assertEquals(result.text.length, result.selection)
    }

    @Test
    fun insertMovesAStaleStartPastASurrogatePair() {
        val result =
            MentionComposer.insertMention(
                text = "🙂 rest",
                active = MentionComposer.ActiveQuery(start = 1, query = ""),
                candidate = alice,
            )
        assertEquals("🙂@$aliceNpub rest", result.text)
        assertEquals(("🙂@$aliceNpub").length, result.selection)
    }

    // --- wholeChipBackspace -------------------------------------------------

    @Test
    fun backspaceAtChipRightEdgeDeletesWholeChip() {
        val chip = "@$aliceNpub"
        val oldText = "hey $chip"
        val oldCaret = oldText.length
        // The IME's single-char deletion: drop the last char, caret back one.
        val newText = oldText.dropLast(1)
        val newCaret = oldCaret - 1
        val result = MentionComposer.wholeChipBackspace(oldText, oldCaret, newText, newCaret)
        assertEquals("hey ", result!!.text)
        assertEquals("hey ".length, result.selection)
    }

    @Test
    fun firstBackspaceAfterInsertionDeletesChipAndTrailingSpace() {
        // Reviewer's case: immediately after insertMention the caret sits past
        // the trailing space (`@npub1… ▮`). The first Backspace must delete the
        // whole chip + the space in one keypress, not just the space.
        val text = "hey @al"
        val active = MentionComposer.activeMentionQuery(text, text.length)!!
        val inserted = MentionComposer.insertMention(text, active, alice)
        // Sanity: the caret really is past the trailing space.
        assertEquals("hey @$aliceNpub ", inserted.text)
        assertEquals(inserted.text.length, inserted.selection)
        // The IME single-char Backspace removes the trailing space.
        val oldText = inserted.text
        val oldCaret = inserted.selection
        val newText = oldText.dropLast(1)
        val newCaret = oldCaret - 1
        val result = MentionComposer.wholeChipBackspace(oldText, oldCaret, newText, newCaret)
        // Whole chip + space gone in one keypress.
        assertEquals("hey ", result!!.text)
        assertEquals("hey ".length, result.selection)
    }

    /** A chip is removed whole only by a single Backspace at its edge, and any other edit passes through. */
    @Test
    fun wholeChipBackspaceIgnoresEditsThatAreNotASingleBackspaceAtAChipEdge() {
        val afterChip = "@$aliceNpub world"
        listOf(
            "trailing space after plain text" to Triple("hello ", 6, "hello"),
            "plain text" to Triple("hello", 5, "hell"),
            "plain text after a chip" to Triple(afterChip, afterChip.length, afterChip.dropLast(1)),
        ).forEach { (label, edit) ->
            val (oldText, oldCaret, newText) = edit
            assertNull(label, MentionComposer.wholeChipBackspace(oldText, oldCaret, newText, oldCaret - 1))
        }
        // A two-char shrink is not a single Backspace.
        assertNull(MentionComposer.wholeChipBackspace("x@$aliceNpub", "x@$aliceNpub".length, "x", 1))
    }

    // --- repairChipDeletion (#607: swipe-delete partial-chip repair) --------

    @Test
    fun repairSingleCharInteriorDeleteRemovesWholeChip() {
        // Swipe-delete fires a per-char delete that lands INSIDE the chip (not
        // at its right edge), which wholeChipBackspace's chipEndingAt misses.
        val chip = "@$aliceNpub"
        val oldText = "hey $chip rest"
        // Remove one char from the middle of the npub body.
        val cut = "hey ".length + 10
        val newText = oldText.removeRange(cut, cut + 1)
        val result = MentionComposer.repairChipDeletion(oldText, newText)
        assertEquals("hey  rest", result!!.text)
        assertEquals("hey ".length, result.selection)
    }

    @Test
    fun repairMultiCharSwipeDeleteRemovesWholeChip() {
        // The classic swipe-delete: several chars removed from the chip tail in
        // one onValueChange. Falls through wholeChipBackspace entirely.
        val chip = "@$aliceNpub"
        val oldText = "hey $chip"
        // Drop the last 12 chars (chops the chip into a truncated @npub1… run).
        val newText = oldText.dropLast(12)
        val result = MentionComposer.repairChipDeletion(oldText, newText)
        // The whole chip is gone, leaving only the leading text.
        assertEquals("hey ", result!!.text)
        assertEquals("hey ".length, result.selection)
    }

    @Test
    fun repairWordDeleteStartingAtOwnedTrailingSpaceRemovesWholeChip() {
        val chip = "@$aliceNpub"
        val oldText = "hey $chip following words"
        val deleteStart = "hey $chip".length
        val newText = oldText.removeRange(deleteStart, oldText.length)
        val result = MentionComposer.repairChipDeletion(oldText, newText, includeAdjacentOwnedSeparator = true)
        assertEquals("hey ", result!!.text)
        assertEquals("hey ".length, result.selection)
    }

    @Test
    fun repairWhitespaceDeleteAfterChipLeavesChipIntact() {
        val chip = "@$aliceNpub"
        val oldText = "$chip   following"
        val deleteStart = chip.length
        val newText = oldText.removeRange(deleteStart, deleteStart + 2)
        val result = MentionComposer.repairChipDeletion(oldText, newText, includeAdjacentOwnedSeparator = true)
        assertNull(result)
    }

    @Test
    fun repairDeleteFromFirstChipSeparatorIntoSecondChipRemovesBothChips() {
        val aliceChip = "@$aliceNpub"
        val bobChip = "@$bobNpub"
        val oldText = "$aliceChip $bobChip tail"
        val deleteStart = aliceChip.length
        val deleteEnd = deleteStart + 1 + 10
        val newText = oldText.removeRange(deleteStart, deleteEnd)
        val result = MentionComposer.repairChipDeletion(oldText, newText, includeAdjacentOwnedSeparator = true)
        assertEquals(" tail", result!!.text)
        assertEquals(0, result.selection)
        assertTrue(MentionComposer.chipRanges(result.text).isEmpty())
    }

    @Test
    fun perCharacterSwipeBurstNeverPublishesAPartialChip() {
        val chip = "@$aliceNpub"
        var current = "hey $chip "
        repeat(3) {
            val proposed = current.dropLast(1)
            val repaired =
                MentionComposer.wholeChipBackspace(current, current.length, proposed, proposed.length)
                    ?: MentionComposer.repairChipDeletion(current, proposed)
            current = repaired?.text ?: proposed
            assertTrue(MentionComposer.chipRanges(current).all { range -> current.substring(range) == chip })
        }
        assertEquals("he", current)
    }

    @Test
    fun selectionDeleteEndingAtChipRightEdgeSwallowsTheWholeChip() {
        val chip = "@$aliceNpub"
        val oldText = "before $chip after"
        val chipEnd = "before $chip".length
        val deleteStart = chipEnd - 8
        val newText = oldText.removeRange(deleteStart, chipEnd)
        val result = MentionComposer.repairChipDeletion(oldText, newText)
        assertEquals("before  after", result!!.text)
        assertEquals("before ".length, result.selection)
    }

    @Test
    fun repairDeleteSpanningChipAndAdjacentTextRemovesChipAndSpan() {
        val chip = "@$aliceNpub"
        val oldText = "hi $chip there"
        // Delete from inside the chip body through into " the" of "there".
        val delStart = "hi ".length + 8 // inside the chip
        val delEnd = "hi $chip th".length // a few chars into "there"
        val newText = oldText.removeRange(delStart, delEnd)
        val result = MentionComposer.repairChipDeletion(oldText, newText)
        // The whole chip is swallowed; the deletion's tail past the chip stays.
        assertEquals("hi ere", result!!.text)
        assertEquals("hi ".length, result.selection)
    }

    /** Chip repair leaves a clean deletion of the whole chip, plain text edits and insertions untouched. */
    @Test
    fun repairLeavesCleanDeletionsAndInsertionsAlone() {
        val chip = "@$aliceNpub"
        listOf(
            "chip deleted in full" to ("hey $chip rest" to "hey  rest"),
            "plain text deletion" to ("hello world" to "hello orld"),
            "trailing text after an intact chip" to ("$chip world" to "$chip worl"),
            "insertion" to ("hey $chip" to "hey ${chip}x"),
        ).forEach { (label, edit) -> assertNull(label, MentionComposer.repairChipDeletion(edit.first, edit.second)) }
    }

    @Test
    fun repairRemovesAllPartiallyHitChipsInRange() {
        // A swipe-delete that cuts across two adjacent chips removes both whole.
        val chip = "@$aliceNpub"
        val oldText = "$chip $chip"
        // Delete from inside the first chip through inside the second chip.
        val delStart = 8 // inside first chip
        val delEnd = oldText.length - 8 // inside second chip
        val newText = oldText.removeRange(delStart, delEnd)
        val result = MentionComposer.repairChipDeletion(oldText, newText)
        // Everything from the first chip's start to the second chip's end goes;
        // the single space between them is interior to the widened range.
        assertEquals("", result!!.text)
        assertEquals(0, result.selection)
    }

    @Test
    fun repairResultIsNeverItselfAPartialChip() {
        // The repaired text must not contain a truncated chip run: after repair,
        // every `@npub1…` run is either gone or full-length.
        val chip = "@$aliceNpub"
        val oldText = "ping $chip pong"
        // Truncate the chip mid-body.
        val cut = "ping $chip".length - 5
        val newText = oldText.removeRange(cut, "ping $chip".length)
        val result = MentionComposer.repairChipDeletion(oldText, newText)!!
        // No chip ranges remain (the only chip was partially hit → fully removed).
        assertTrue(MentionComposer.chipRanges(result.text).isEmpty())
        assertEquals("ping  pong", result.text)
    }

    // --- chipRanges ---------------------------------------------------------

    @Test
    fun chipRangesFindsWordBoundaryChips() {
        val chip = "@$aliceNpub"
        val text = "hi $chip and $chip!"
        val ranges = MentionComposer.chipRanges(text)
        assertEquals(2, ranges.size)
        // Each range covers exactly the chip text.
        ranges.forEach { r -> assertEquals(chip, text.substring(r.first, r.last + 1)) }
    }

    @Test
    fun chipRangesIgnoresAtInsideWord() {
        // `foo@npub1…` is not a word-boundary chip.
        val text = "foo@$aliceNpub"
        assertTrue(MentionComposer.chipRanges(text).isEmpty())
    }

    // --- visualText ----------------------------------------------------------

    @Test
    fun visualTextShowsCandidateDisplayNameButKeepsOriginalOffsets() {
        val text = "hey @$aliceNpub now"
        val visual = MentionComposer.visualText(text, candidates)
        assertEquals("hey @Alice now", visual.text)
        assertEquals(text.length, visual.transformedToOriginal(visual.text.length))
        assertEquals("hey @Alice".length, visual.originalToTransformed("hey @$aliceNpub".length))
        assertEquals("hey @$aliceNpub".length, visual.transformedToOriginal("hey @Alice".length))
    }

    @Test
    fun editingVisualTextKeepsTerminalPastedNpubUntransformed() {
        val text = "hello @$aliceNpub"
        val visual = MentionComposer.editingVisualText(text, candidates)
        assertEquals(text, visual.text)
        assertTrue(visual.ranges.isEmpty())
        assertEquals(text.length, visual.originalToTransformed(text.length))
        assertEquals(text.length, visual.transformedToOriginal(text.length))
    }

    @Test
    fun editingVisualTextStillTransformsChipsBeforeTerminalPastedNpub() {
        val text = "@$aliceNpub and @$bobNpub"
        val visual = MentionComposer.editingVisualText(text, candidates)
        assertEquals("@Alice and @$bobNpub", visual.text)
        assertEquals(1, visual.ranges.size)
        assertEquals("@Alice", visual.text.substring(visual.ranges.single().transformed))
        assertEquals(text.length, visual.transformedToOriginal(visual.text.length))
    }

    @Test
    fun visualTextFallsBackToShortNpubForUnresolvedChip() {
        val text = "hey @$aliceNpub"
        val visual = MentionComposer.visualText(text, emptyList())
        assertEquals("hey @npub1qqq...", visual.text)
        assertTrue(visual.text.length < text.length)
    }

    @Test
    fun visualTextDoesNotRenderFullNpubAsDisplayName() {
        val rawNpubCandidate = alice.copy(displayName = aliceNpub)
        val visual = MentionComposer.visualText("@$aliceNpub", listOf(rawNpubCandidate))
        assertEquals("@npub1qqq...", visual.text)
    }

    @Test
    fun visualTextKeepsNpubPrefixedDisplayNameThatIsNotRawNpub() {
        val npubNamedCandidate = alice.copy(displayName = "npub1_collector_of_things")
        val visual =
            MentionComposer.visualText(
                "@$aliceNpub",
                MentionComposer.candidatesByNpub(listOf(npubNamedCandidate)),
            )
        assertEquals("@npub1_collector_of_things", visual.text)
    }

    // --- clampSelectionOutOfChips -------------------------------------------

    @Test
    fun clampPushesCaretOutOfChipInteriorToNearerEdge() {
        val chip = "@$aliceNpub"
        val text = "hey $chip rest"
        val chipStart = "hey ".length
        val chipEnd = chipStart + chip.length // one-past the chip
        // A caret 2 chars into the chip snaps back to the left edge.
        val nearLeft = MentionComposer.clampSelectionOutOfChips(text, chipStart + 2, chipStart + 2)
        assertEquals(chipStart, nearLeft.start)
        assertEquals(chipStart, nearLeft.end)
        // A caret 2 chars before the chip end snaps forward to the right edge.
        val nearRight = MentionComposer.clampSelectionOutOfChips(text, chipEnd - 2, chipEnd - 2)
        assertEquals(chipEnd, nearRight.start)
        assertEquals(chipEnd, nearRight.end)
    }

    @Test
    fun clampLeavesChipEdgesUntouched() {
        val chip = "@$aliceNpub"
        val text = "hey $chip rest"
        val chipStart = "hey ".length
        val chipEnd = chipStart + chip.length
        // Left edge stays.
        assertEquals(
            MentionComposer.Selection(chipStart, chipStart),
            MentionComposer.clampSelectionOutOfChips(text, chipStart, chipStart),
        )
        // Right edge stays.
        assertEquals(
            MentionComposer.Selection(chipEnd, chipEnd),
            MentionComposer.clampSelectionOutOfChips(text, chipEnd, chipEnd),
        )
    }

    @Test
    fun clampLeavesPlainTextCaretsUntouched() {
        val text = "no chips here"
        assertEquals(MentionComposer.Selection(3, 7), MentionComposer.clampSelectionOutOfChips(text, 3, 7))
    }

    @Test
    fun clampSnapsBothSelectionEndpointsIndependently() {
        val chip = "@$aliceNpub"
        val text = "$chip and $chip"
        val firstStart = 0
        val secondStart = "$chip and ".length
        val secondEnd = secondStart + chip.length
        // A selection that starts inside the first chip near its left edge and
        // ends inside the second chip near its right edge: each endpoint snaps
        // to its own nearer edge.
        val clamped = MentionComposer.clampSelectionOutOfChips(text, firstStart + 1, secondEnd - 1)
        assertEquals(firstStart, clamped.start)
        assertEquals(secondEnd, clamped.end)
    }

    @Test
    fun linearChipScannerHandlesBech32BoundariesAndNonBoundaryPrefixes() {
        // Excluded Bech32 characters ('b', 'i', 'o', '1') terminate a chip run, and a bare "@npub1" is not a chip.
        assertTrue(MentionComposer.chipRanges("@npub1").isEmpty())
        assertTrue(MentionComposer.chipRanges("@npub1! @npub1b @npub1i @npub1o @npub11").isEmpty())
        assertTrue(MentionComposer.chipRanges("@npub1@npub1qqq").isEmpty())
        assertEquals(listOf(0..6), MentionComposer.chipRanges("@npub1a@npub1b"))
        assertEquals(listOf(0..9), MentionComposer.chipRanges("@npub1qqqqb"))
        assertEquals(8, firstMentionChipStart("@npub1! @npub1qqq"))
        assertEquals(-1, firstMentionChipStart("email@npub1qqqq"))
        assertEquals(0..9, mentionChipEndingAt("@npub1qqqq!", 10))
        assertNull(mentionChipEndingAt("@npub1qqqq", 9))
        assertNull(mentionChipEndingAt("foo@npub1qqqq", 13))
        assertTrue(MentionComposer.looksLikeFullNpub(aliceNpub.uppercase(Locale.ROOT)))
        assertTrue(!MentionComposer.looksLikeFullNpub("npub1" + "b".repeat(58)))
    }

    @Test
    fun editingVisualTextHandlesTerminalChipDirectlyAfterNonTerminalChip() {
        val text = "@$aliceNpub @$bobNpub"
        val visual = MentionComposer.editingVisualText(text, candidates)
        assertEquals("@Alice @$bobNpub", visual.text)
        assertEquals(listOf(0 until "@Alice".length), visual.ranges.map { it.transformed })
        assertEquals(text.length, visual.originalLength)
    }

    private fun withDefaultLocale(
        locale: Locale,
        block: () -> Unit,
    ) {
        val old = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            block()
        } finally {
            Locale.setDefault(old)
        }
    }
}
