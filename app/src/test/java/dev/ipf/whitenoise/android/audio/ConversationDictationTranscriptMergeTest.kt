package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The words of a piece that failed come from the first transcript, at the place where the piece belongs. */
class ConversationDictationTranscriptMergeTest {
    private val station = "We met at the station this morning."
    private val train = "The train was forty minutes late."
    private val home = "Then we walked home in the rain."

    @Test
    fun combiningMarksDistinguishWordsWhileCanonicalSpellingsAlign() {
        assertEquals("कल कुल", preserveConversationDictationWords("कुल", "कल"))
        assertEquals("café", preserveConversationDictationWords("cafe\u0301", "café"))
    }

    /** The text between the pieces around the gap is filled in, and nothing is written twice. */
    @Test
    fun theFirstTranscriptFillsTheGapBetweenTwoPieces() {
        assertEquals("$station $train $home", fill("$station $train $home", station, null, home))
    }

    /** A short sentence is as important as a long one. */
    @Test
    fun aShortSentenceBeforeTheOnlyPieceIsKept() {
        assertEquals("Take the red one. Call me on Friday.", fill("Take the red one.", null, "Call me on Friday."))
    }

    /** The first transcript ended inside the piece before the gap, so nothing shows what belongs there. */
    @Test
    fun aFirstTranscriptThatStoppedEarlyFillsNothing() {
        assertNull(fill(station, "$station $train", null, home))
    }

    @Test
    fun aGapWithTooManyWordPairsStaysUnfilled() {
        val manyWords = List(1_100) { "word" }.joinToString(" ")

        assertNull(fill(manyWords, null, manyWords))
    }

    /** The piece before the gap is spelled differently, so filling the gap could write its sentence twice. */
    @Test
    fun aGapBehindAnUnknownPieceIsNotFilled() {
        val numbers = "One two three four five six seven eight nine ten."

        assertNull(fill("$numbers Meet at the station.", "1 2 3 4 5 6 7 8 9 10.", null, "Bring a coat."))
    }

    /**
     * Known limit: when the piece after the gap is spelled too differently to match, its sentence appears twice. The
     * first transcript can also have ended inside the failed piece, and leaving its words out would then lose them.
     */
    @Test
    fun anUnknownPieceBehindTheGapCanAppearTwice() {
        val numbers = "One two three four five six seven eight nine ten."

        assertEquals(
            "$station $train $numbers 1 2 3 4 5.",
            fill("$station $train $numbers", station, null, "1 2 3 4 5."),
        )
    }

    /** Two pieces failed around one that is spelled differently. Nothing separates the words of the two. */
    @Test
    fun twoGapsAroundAnUnknownPieceAreNotFilled() {
        assertNull(fill("$station Ten past nine. $home", null, "9:10.", null))
    }

    /** Even when a filled text is shorter, recovery can keep words that only one of the readings heard. */
    @Test
    fun aFilledTextWithFewerLettersDoesNotReplaceTheFirst() {
        val first = "encyclopedia please meet me tomorrow saved"
        val piece = ConversationDictationRecognitionCoordinator.Span(1L, "a b please meet me tomorrow")
        val hearing =
            ConversationDictationSecondHearing()
                .started(ConversationDictationSecondHearing.Request(first, throughSample = 1L, spansBefore = 0))
                .missedPiece(listOf(piece))

        val retained = "a b encyclopedia please meet me tomorrow saved"
        val complete = checkNotNull(hearing).bestOf(listOf(piece), unusedSpanId = -1L, complete = true).single()
        assertEquals(retained, complete.text)
    }

    /** The first transcript ended just behind the gap, so only a few words show where the gap ends. */
    @Test
    fun aFewWordsBehindTheGapAreNotWrittenTwice() {
        assertEquals("$station $train $home", fill("$station $train Then we", station, null, home))
    }

    /** The words of a piece that did not fail stay as that piece heard them. */
    @Test
    fun aDifferentReadingAwayFromTheGapIsWrittenOnce() {
        val misheard = "We waited at the station this morning. $train $home"

        assertEquals("$station $train $home", fill(misheard, station, null, home))
    }

    /** A later match can use every remaining first-pass word without filling the gap. */
    @Test
    fun anEmptyGapBetweenMatchedPiecesStaysUnfilled() {
        val firstPass = "We met at the station this mourning. $train $home"

        assertNull(fill(firstPass, "$station $train", null, home))
    }

    /** A phrase that is said twice does not move the words between its two places. */
    @Test
    fun aRepeatedPhraseKeepsTheOrder() {
        val phrase = "Please leave the package by the door."
        val camera = "The camera is recording."

        assertEquals("$phrase $train $camera $phrase", fill("$phrase $train $phrase", null, "$camera $phrase"))
        assertEquals("$phrase $train $phrase $camera", fill("$phrase $train $phrase", phrase, null, camera))
    }

    /** Several pieces can fail. */
    @Test
    fun everyGapIsFilled() {
        val door = "Please leave the package by the door."

        assertEquals("$station $train $home $door", fill("$station $train $home $door", null, train, null, door))
    }

    /** Scripts without spaces are compared by character, and keep their punctuation and spacing. */
    @Test
    fun scriptsWithoutSpacesKeepTheirPunctuation() {
        val start = "\u201c\u4eca\u5929\u65e9\u4e0a\u6211\u4eec\u5728\u8f66\u7ad9\u89c1\u9762\uff0c"
        val end = "\u7136\u540e\u4e00\u8d77\u8d70\u8def\u56de\u5bb6\u3002\u201d"

        assertEquals(start + end, fill(start + end, null, ""))
        assertEquals(start + end, fill(start + end, start, null))
        assertEquals(start + end, fill(start, null, end))
    }

    /** Two numbers with a space between them stay two numbers where the transcripts meet. */
    @Test
    fun aSpaceAtTheCutStays() {
        val votes = "\u7968\u306f\uff13 \uff12\u3067\u3059\u3002"

        assertEquals(votes, fill(votes, "\u7968\u306f\uff13", null))
    }

    @Test
    fun fullWidthNumbersFromSeparateHearingsStaySeparate() {
        assertEquals("番号は３ ２を選ぶ", fill("番号は３", null, "２を選ぶ"))
        assertEquals("番号は３４ ２５を選ぶ", fill("番号は３４", null, "２５を選ぶ"))
    }

    /** One word on both sides of a gap can be the end of one sentence and the start of the next. */
    @Test
    fun oneSharedWordNextToAGapIsNotDropped() {
        assertEquals(
            "Cancel the event on Friday. Friday or Saturday could work.",
            fill("Cancel the event on Friday.", null, "Friday or Saturday could work."),
        )
    }

    /** The same single-word overlap without a sentence boundary is still ambiguous. */
    @Test
    fun oneSharedWordWithinASentenceIsNotDropped() {
        assertEquals("meet at noon and bring bring a coat", fill("meet at noon and bring", null, "bring a coat"))
    }

    /** An empty first transcript fills nothing, and without any piece the first transcript is all there is. */
    @Test
    fun anEmptySideLeavesTheOther() {
        assertNull(fill("", "One two.", null))
        assertEquals("One two.", fill("One two.", null))
    }

    @Test
    fun anEmojiCannotFillTheLastUnheardPiece() {
        val text = "$station \uD83D\uDE0A"

        assertNull(fillConversationDictationGaps(text, listOf(station), setOf(1), endNeedsWords = true))
    }

    @Test
    fun aSupplementaryLetterCanFillTheLastUnheardPiece() {
        val text = "$station \uD801\uDC00"

        assertEquals(text, fillConversationDictationGaps(text, listOf(station), setOf(1), endNeedsWords = true))
    }

    /** Fills [first] into the places where [pieces] has null. */
    private fun fill(
        first: String,
        vararg pieces: String?,
    ): String? {
        val gaps = pieces.indices.filter { pieces[it] == null }.map { index -> pieces.take(index).count { it != null } }
        return fillConversationDictationGaps(first, pieces.filterNotNull(), gaps.toSet())
    }
}
