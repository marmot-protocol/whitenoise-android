package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.text.AnnotatedString
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.MARKDOWN_SPEAKABLE_MAX_LENGTH
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.ready
import dev.ipf.whitenoise.android.ui.conversation.media.textAttachmentTtsEntry
import dev.ipf.whitenoise.android.ui.legacyTextToSpeakableProjection
import dev.ipf.whitenoise.android.ui.plainLeavesToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Slices cover a long plain text exactly, whatever its lines and characters are. */
class ReaderTextSlicesTest {
    /** Text that fits the first layout keeps its one leaf and its ID. */
    @Test
    fun shortTextIsOnePlainLeaf() {
        for (text in listOf("", "One line.", "a\r\nb\n", "x".repeat(8_192))) {
            assertEquals(
                listOf(ReaderTextSlice("plain", 0, text.length, endsLine = false)),
                readerTextSlices(text).toList(),
            )
        }
    }

    /** Every character is in one slice, apart from the newlines slices end at, and no slice is empty or oversized. */
    @Test
    fun slicesRebuildTheSource() {
        for ((name, text) in longTexts) {
            val slices = readerTextSlices(text).toList()
            assertTrue(name, slices.size > 1)
            assertEquals(name, slices.size, slices.map { it.leafId }.distinct().size)
            assertTrue(name, slices.all { it.end - it.start in 1..4_097 })
            val rebuilt = slices.joinToString("") { text.substring(it.start, it.end) + if (it.endsLine) "\n" else "" }
            assertEquals(name, text, rebuilt)
        }
    }

    /** A cut inside a line never separates a surrogate pair or a combining mark from its base character. */
    @Test
    fun longLinesAreCutBetweenVisibleCharacters() {
        // One leading character moves every pair and every sequence across the slice length.
        for (unit in listOf("\uD83D\uDE00", "e\u0301", "e\u0301\u0323\u0308")) {
            for (lead in listOf("", "a", "ab", "abc")) {
                val text = lead + unit.repeat(20_000 / unit.length)
                val cuts = readerTextSlices(text).drop(1).map { it.start }.toList()
                assertTrue(cuts.isNotEmpty())
                assertTrue(cuts.all { (it - lead.length) % unit.length == 0 })
            }
        }
    }

    /** A character sequence longer than a slice stays whole. */
    @Test
    fun oversizedCombiningSequenceStaysWhole() {
        val sequence = "e" + "\u0301".repeat(6_000)
        val text = sequence + " plain text".repeat(1_000)
        assertTrue(readerTextSlices(text).first().end >= sequence.length)
    }

    /** CRLF is never cut in half: a slice ends with the carriage return only where its newline follows. */
    @Test
    fun carriageReturnStaysWithItsNewline() {
        val text = "A line of a Windows file.\r\n".repeat(2_000)
        val slices = readerTextSlices(text).toList()
        assertTrue(slices.dropLast(1).all { it.endsLine && text[it.end - 1] == '\r' })
        assertEquals("\r\n", text.takeLast(2))
        assertTrue(text.substring(slices.last().start).endsWith("\r\n"))
    }

    /** A Windows line end anywhere around the slice limit is one line break, never a slice with only a return. */
    @Test
    fun aWindowsLineEndAtTheSliceLimitAddsNoEmptySlice() {
        for (length in 4_094..4_097) {
            val text = "x".repeat(length) + "\r\n" + "y".repeat(5_000)
            val shown = readerTextSlices(text).map { text.substring(it.start, it.end) }.toList()
            assertTrue("$length", shown.none(String::isBlank))
            if (length <= 4_096) assertEquals(listOf("x".repeat(length) + "\r", "y".repeat(4_096)), shown.take(2))
        }
    }

    /** Selected fragments join into the source text, with a newline only where the source has one. */
    @Test
    fun selectedFragmentsJoinIntoTheSource() {
        for ((name, text) in longTexts) {
            val document = AnnotatedString(text)
            val contents = readerTextSlices(text).map { it.contentOf(document) }.toList()
            assertEquals(name, text, joinSelectedFragments(contents))
            val partial = listOf(contents[0].subSequence(2, contents[0].length), contents[1].subSequence(0, 7))
            val expected = text.substring(2, readerTextSlices(text).elementAt(1).start + 7)
            assertEquals(name, expected, joinSelectedFragments(partial))
        }
        // Separate texts of a Markdown document are still separate lines.
        assertEquals("a\nb", joinSelectedFragments(listOf(AnnotatedString("a"), AnnotatedString("b"))))
    }

    /** A code fence that opens in an earlier slice still keeps its shortcodes literal. */
    @Test
    fun codeSpanAcrossSlicesKeepsShortcodesLiteral() {
        val text = "```\n" + "code line\n".repeat(1_500) + ":marmot:\n```\n" + "text\n".repeat(10) + ":marmot:"
        val document = EmojiShortcodes.annotate(AnnotatedString(text))
        val emoji =
            readerTextSlices(text)
                .map { it.contentOf(document) }
                .sumOf { it.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, it.length).size }
        assertEquals(1, emoji)
    }

    /** A shortcode at the slice length stays in one slice, with nothing around it that a line could be cut after. */
    @Test
    fun shortcodeInAnUnbrokenLineStaysWhole() {
        // Every position from just before the slice length to just after it.
        for (lead in 4_080..4_100) {
            // The second code of two that share a colon is none for the renderer, which reads them in order.
            for ((codes, code) in listOf(":marmot:" to ":marmot:", ":wn:marmot:" to ":wn:")) {
                val text = "x".repeat(lead) + codes + "x".repeat(5_000)
                val slices = readerTextSlices(text).toList()
                assertEquals(text, slices.joinToString("") { text.substring(it.start, it.end) })
                val holding = slices.count { code in text.substring(it.start, it.end) }
                assertEquals("$code of $codes after $lead characters", 1, holding)
            }
        }
    }

    /** Shortcodes that share their colons are cut only between the ones the renderer finds. */
    @Test
    fun noCutSplitsAShortcodeOfALongChain() {
        val chains =
            listOf(
                ":" + "marmot:".repeat(1_500),
                ":a".repeat(9_000),
                ":wn:marmot:".repeat(1_500),
                "10:12:33".repeat(2_000),
            )
        for (chain in chains) {
            for (lead in 0..8) {
                val text = "x".repeat(lead) + chain
                val document = EmojiShortcodes.annotate(AnnotatedString(text))
                val shown = document.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, text.length)
                val cuts = readerTextSlices(text).drop(1).map { it.start }.toList()
                assertTrue(cuts.isNotEmpty())
                for (cut in cuts) {
                    val split = shown.filter { it.start < cut && cut < it.end }
                    assertEquals("cut at $cut after $lead characters of ${chain.take(12)}", emptyList<Any>(), split)
                    assertEquals(null, EmojiShortcodes.startOfShortcodeAcross(text, 0, cut))
                }
            }
        }
    }

    /** Looking for a shortcode at a cut reads no further than the longest one could reach. */
    @Test
    fun theSearchForAShortcodeIsBounded() {
        var furthest = 0
        val text = "x".repeat(4_000) + ":" + "a".repeat(500_000)
        val recording =
            object : CharSequence by text {
                override fun get(index: Int): Char = text[index].also { furthest = maxOf(furthest, index) }

                override fun subSequence(
                    startIndex: Int,
                    endIndex: Int,
                ) = text.subSequence(startIndex, endIndex).also { furthest = maxOf(furthest, endIndex - 1) }
            }
        assertEquals(null, EmojiShortcodes.startOfShortcodeAcross(recording, 0, 4_096))
        assertTrue("read up to $furthest", furthest <= 4_096 + EmojiShortcodes.MAX_CODE_LENGTH)
    }

    /** Speech says the same words as before, and every spoken span names the slice and offset that shows it. */
    @Test
    fun speechKeepsItsTextAndMapsEverySpanToItsSlice() {
        for ((name, text) in longTexts) {
            val slices = readerTextSlices(text).associateBy { it.leafId }
            val projection = plainLeavesToSpeakableProjection(readerTextLeaves(text))
            assertEquals(name, legacyTextToSpeakableProjection(text).text, projection.text)
            assertTrue(
                name,
                projection.spans
                    .map { it.leafId }
                    .distinct()
                    .size > 1,
            )
            for (span in projection.spans) {
                val offset = slices.getValue(span.leafId).start
                assertEquals(
                    name,
                    text.substring(offset + span.visibleStart, offset + span.visibleEnd),
                    projection.text.substring(span.spokenStart, span.spokenEnd),
                )
            }
        }
        assertFalse(legacyTextToSpeakableProjection("One. Two.").spans.any { it.leafId != "plain" })
    }

    /** Punctuation of a link that starts in an earlier slice, or is cut in its scheme, names no sentence to read. */
    @Test
    fun punctuationOfALinkAcrossSlicesNamesNoSentence() {
        val link = "https://example.invalid/"
        val endings = ".segment Speak now.\n" + "x".repeat(4_200)
        val cases =
            listOf(
                "Start. $link" + "a".repeat(4_100) + endings,
                // Longer than a whole slice, so the slice before the tapped one has no scheme either.
                "Start. $link" + "a".repeat(9_000) + endings,
                // The first slice ends inside the scheme.
                "Start. ".padEnd(4_091, 'y') + "/" + link + "a".repeat(20) + endings,
                "Start. www.example.invalid/" + "a".repeat(4_100) + endings,
            )
        for (text in cases) {
            val entry = entryOf(text)
            val slice = readerTextSlices(text).last { it.start <= text.indexOf(".segment") }
            val shown = text.substring(slice.start, slice.end)
            val inLink = RenderedTextHit(slice.leafId, shown, shown.indexOf(".segment"))
            assertNull(text.take(20), preparedHitFromRenderedHit(entry, inLink))
            val spoken = RenderedTextHit(slice.leafId, shown, shown.indexOf("Speak"))
            assertEquals(shown.indexOf("Speak"), preparedHitFromRenderedHit(entry, spoken)?.renderedOffset)
        }
    }

    /** A newline between two slices ends a word, so a link beside it is found and the words across it are not in it. */
    @Test
    fun aNewlineBetweenSlicesSeparatesALinkFromTheWordsAcrossIt() {
        val link = "https://example.invalid/foo.bar"
        // The first line fills the first slice, so the second line starts the next one.
        val afterWord = "Start. ".padEnd(4_092, 'y') + "word\n$link Speak now.\n" + "x".repeat(4_200)
        val beforeWord = "Start. ".padEnd(4_064, 'y') + " $link\nSpeak now.\n" + "x".repeat(4_200)
        for ((text, tapped) in listOf(afterWord, beforeWord).flatMap { listOf(it to ".bar", it to "Sp") }) {
            val slices = readerTextSlices(text)
            assertTrue(slices.first().endsLine)
            val slice = slices.last { it.start <= text.indexOf(tapped) }
            val shown = text.substring(slice.start, slice.end)
            val tap = RenderedTextHit(slice.leafId, shown, shown.indexOf(tapped))
            val hit = preparedHitFromRenderedHit(entryOf(text), tap)
            assertEquals(tapped, shown.indexOf(tapped).takeIf { tapped == "Sp" }, hit?.renderedOffset)
        }
    }

    /** Cutting a long line takes nothing from the length that is read, while a newline between slices counts once. */
    @Test
    fun slicesReadAsMuchAsTheUncutText() {
        val lines = "x".repeat(4_096) + "\n"
        for (text in listOf("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH), "a".repeat(40_000), lines.repeat(10))) {
            val projection = plainLeavesToSpeakableProjection(readerTextLeaves(text))
            assertEquals(legacyTextToSpeakableProjection(text).text.length, projection.text.length)
        }
    }

    /** Reading stops where the uncut text stops, also when that is a little early to keep a flag whole. */
    @Test
    fun nothingIsReadAfterAFlagThatDidNotFit() {
        val tags = "gbeng\u007F".map { String(Character.toChars(0xE0000 + it.code)) }
        val england = "\uD83C\uDFF4" + tags.joinToString("")
        for (before in MARKDOWN_SPEAKABLE_MAX_LENGTH - 8..MARKDOWN_SPEAKABLE_MAX_LENGTH) {
            val text = "a".repeat(before) + england + "b".repeat(8_192)
            val projection = plainLeavesToSpeakableProjection(readerTextLeaves(text))
            assertEquals("$before", legacyTextToSpeakableProjection(text).text, projection.text)
        }
    }

    /** What the reader hands to speech for [text]. */
    private fun entryOf(text: String) = textAttachmentTtsEntry(ready(text).preview, "alice", "Alice", "message", 0)

    private companion object {
        /** Long texts with different line lengths, line ends and scripts. */
        val longTexts =
            mapOf(
                "log" to (1..900).joinToString("\n") { "12:0${it % 10}:15 I/Relay($it): round $it done. Next." },
                "windows" to (1..900).joinToString("\r\n", postfix = "\r\n") { "Line $it ends the Windows way." },
                "blank lines" to "\n".repeat(5_000) + "End." + "\n".repeat(5_000) + "Tail.\n",
                "json" to "{\"key\":12345,\"other\":true},".repeat(900),
                "words" to "Long words, all in one line. ".repeat(900),
                "unbroken" to "QUJDREVGR0hJSktM".repeat(900),
                "emoji" to "\uD83D\uDE00 smile \uD83D\uDC4D\uD83C\uDFFD. ".repeat(900),
                "short then long" to "abc\n" + "x".repeat(9_000) + "\nend",
            )
    }
}
