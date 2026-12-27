package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import dev.ipf.whitenoise.android.audio.tts.speech.scanAll
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.PlainTextLeaf
import java.text.BreakIterator
import java.util.Locale

/** The most text one slice holds, unless a single character sequence is longer. */
private const val SLICE_LENGTH = 4_096

/** A text up to this length is one leaf, so it is laid out exactly as an unsliced text. */
private const val UNSLICED_LENGTH = 2 * SLICE_LENGTH

/** Text after a slice that decides whether the slice may end there, such as a following combining mark. */
private const val BOUNDARY_LOOKAHEAD = 64
private const val PLAIN_LEAF_ID = "plain"
private const val SOFT_BREAK_TAG = "reader-soft-break"

/**
 * One part of a long plain text, which the reader measures on its own. A slice ends before a newline whenever it can,
 * and that newline is in no slice because the next one starts on a new line anyway. [endsLine] says so.
 *
 * [leafId] ends in two numbers. The first counts the newlines left out between slices so far, and the second counts
 * the slices since the last of them, so only slices with no newline between them share the first.
 */
internal data class ReaderTextSlice(
    val leafId: String,
    val start: Int,
    val end: Int,
    val endsLine: Boolean,
)

/**
 * Cuts [text] into slices in reading order, or into one slice when it is short. Only the slices taken are computed.
 * Line breaks come first. A line longer than a slice is cut after a space or a separator, and otherwise between two
 * characters as the user sees them, so surrogate pairs, combining sequences and CRLF stay whole, and never inside an
 * emoji shortcode, which both slices would show as its picture.
 */
internal fun readerTextSlices(text: String): Sequence<ReaderTextSlice> =
    if (text.length <= UNSLICED_LENGTH) {
        sequenceOf(ReaderTextSlice(PLAIN_LEAF_ID, 0, text.length, endsLine = false))
    } else {
        sequence {
            var start = 0
            var run = 0
            var part = 0
            while (start < text.length) {
                val end = sliceEnd(text, start)
                val endsLine = end < text.length && text[end] == '\n'
                yield(ReaderTextSlice("$PLAIN_LEAF_ID/$run/$part", start, end, endsLine))
                start = if (endsLine) end + 1 else end
                part = if (endsLine) 0 else part + 1
                if (endsLine) run++
            }
        }
    }

/** The leaves speech is projected from, which are the ones the reader renders. */
internal fun readerTextLeaves(text: String): Sequence<PlainTextLeaf> =
    readerTextSlices(text).map { PlainTextLeaf(it.leafId, text.substring(it.start, it.end), it.endsLine) }

/**
 * [text] of the leaf [leafId] with the rest of a word that begins or ends in the slices next to it, and where [text]
 * starts in that. A slice beyond a newline has another first number in its ID, so its words are never added.
 */
internal fun withWordsCutBySlices(
    leafId: String,
    text: String,
    leaves: Map<String, String>,
): Pair<String, Int> {
    if (!leafId.startsWith("$PLAIN_LEAF_ID/")) return text to 0
    val run = leafId.substringBeforeLast('/')
    val part = leafId.substringAfterLast('/').toInt()
    var before = ""
    var previous = part
    do {
        val slice = leaves["$run/${--previous}"].orEmpty()
        val word = slice.takeLastWhile { !it.isWhitespace() }
        before = word + before
    } while (slice.isNotEmpty() && word.length == slice.length)
    val after = leaves["$run/${part + 1}"].orEmpty().takeWhile { !it.isWhitespace() }
    return before + text + after to before.length
}

/**
 * Where the slice from [start] ends. The rest of the text is taken whole once no more than one character is left. A
 * carriage return right at the limit joins the line that it and its newline end, or it would show as an empty line.
 */
private fun sliceEnd(
    text: String,
    start: Int,
): Int {
    val limit = start + SLICE_LENGTH
    if (limit >= text.lastIndex) return text.length
    val reach = if (text[limit] == '\r') limit + 1 else limit
    val end = (reach downTo start + 1).firstOrNull { text[it] == '\n' } ?: softBreak(text, start, limit)
    return if (end >= text.lastIndex) text.length else end
}

/** Cuts a line that is longer than a slice, at [limit] or as closely before it as the text allows. */
private fun softBreak(
    text: String,
    start: Int,
    limit: Int,
): Int {
    val characters = BreakIterator.getCharacterInstance(Locale.ROOT)
    characters.setText(text.substring(start, minOf(text.length, limit + BOUNDARY_LOOKAHEAD)))
    val separator =
        (limit downTo start + SLICE_LENGTH / 2).firstOrNull {
            isSeparator(text[it - 1]) && characters.isBoundary(it - start)
        }
    val cut = start + characters.preceding(SLICE_LENGTH + 1)
    // No slice starts inside a shortcode, so reading on from this one finds the same ones as reading the whole text.
    val boundary = separator ?: EmojiShortcodes.startOfShortcodeAcross(text, start, cut) ?: cut
    if (boundary > start) return boundary
    // One character sequence fills the whole slice. Splitting it would change what it shows, so it stays whole.
    characters.setText(text.substring(start))
    val next = characters.following(SLICE_LENGTH)
    return if (next == BreakIterator.DONE) text.length else start + next
}

/**
 * Where the shortcode starts that a cut at [cut] would split, or null without one. Reads [text] from [start], which
 * is in no shortcode, to at most one shortcode past the cut.
 */
internal fun EmojiShortcodes.startOfShortcodeAcross(
    text: CharSequence,
    start: Int,
    cut: Int,
): Int? {
    val end = minOf(text.length, cut + EmojiShortcodes.MAX_CODE_LENGTH + 1)
    val last = shortcodePattern.scanAll(text.subSequence(start, end)).firstOrNull { start + it.range.last >= cut }
    return last?.let { start + it.range.first }?.takeIf { it < cut }
}

/** Characters a long line can be cut after without separating a word or an emoji shortcode. */
private fun isSeparator(character: Char): Boolean = character.isWhitespace() || character == ',' || character == ';'

/** This slice of [document], marked when the source goes on without a newline. */
internal fun ReaderTextSlice.contentOf(document: AnnotatedString): AnnotatedString {
    val content = document.subSequence(start, end)
    if (endsLine || end == document.length) return content
    return buildAnnotatedString {
        append(content)
        addStringAnnotation(SOFT_BREAK_TAG, "", content.length - 1, content.length)
    }
}

/**
 * The source text of a native selection's [fragments], one for each text it touches. Separate texts are separate
 * lines, except where a slice ends inside a long line.
 */
internal fun joinSelectedFragments(fragments: List<AnnotatedString>): String =
    buildString {
        fragments.forEachIndexed { index, fragment ->
            append(fragment.text)
            if (index < fragments.lastIndex && !fragment.endsAtSoftBreak()) append('\n')
        }
    }

/** True when the selection continues into the next slice of the same line. */
private fun AnnotatedString.endsAtSoftBreak(): Boolean {
    val lastCharacter = (length - 1).coerceAtLeast(0)
    return hasStringAnnotations(SOFT_BREAK_TAG, lastCharacter, length)
}
