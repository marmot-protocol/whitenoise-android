package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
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
            var index = 0
            while (start < text.length) {
                val end = sliceEnd(text, start)
                val endsLine = end < text.length && text[end] == '\n'
                yield(ReaderTextSlice("$PLAIN_LEAF_ID/$index", start, end, endsLine))
                start = if (endsLine) end + 1 else end
                index++
            }
        }
    }

/** The leaves speech is projected from, which are the ones the reader renders. */
internal fun readerTextLeaves(text: String): Sequence<PlainTextLeaf> =
    readerTextSlices(text).map { PlainTextLeaf(it.leafId, text.substring(it.start, it.end), it.endsLine) }

/** Where the slice from [start] ends. The rest of the text is taken whole once no more than one character is left. */
private fun sliceEnd(
    text: String,
    start: Int,
): Int {
    val limit = start + SLICE_LENGTH
    if (limit >= text.lastIndex) return text.length
    val end = (limit downTo start + 1).firstOrNull { text[it] == '\n' } ?: softBreak(text, start, limit)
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
    val boundary = separator ?: beforeShortcode(text, start, start + characters.preceding(SLICE_LENGTH + 1))
    if (boundary > start) return boundary
    // One character sequence fills the whole slice. Splitting it would change what it shows, so it stays whole.
    characters.setText(text.substring(start))
    val next = characters.following(SLICE_LENGTH)
    return if (next == BreakIterator.DONE) text.length else start + next
}

/** [cut], or the start of the emoji shortcode it would split. Only a run of them longer than half a slice is cut. */
private fun beforeShortcode(
    text: String,
    start: Int,
    cut: Int,
): Int {
    var end = cut
    while (end > start + SLICE_LENGTH / 2) {
        val opening = (end - 1 downTo start).firstOrNull { !isShortcodeCharacter(text[it]) } ?: return end
        val closing = (end until text.length).firstOrNull { !isShortcodeCharacter(text[it]) } ?: return end
        val splitsShortcode =
            text[opening] == ':' && text[closing] == ':' && closing - opening - 1 in 1..EmojiShortcodes.MAX_CODE_LENGTH
        if (!splitsShortcode) return end
        end = opening
    }
    return cut
}

/** Characters between the colons of an emoji shortcode. */
private fun isShortcodeCharacter(character: Char): Boolean =
    character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' || character == '_' || character == '-'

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
