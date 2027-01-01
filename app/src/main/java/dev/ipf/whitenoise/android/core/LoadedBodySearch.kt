package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownDocumentFfi
import java.util.Locale

/**
 * Keeps the comparison forms and web links of an open chat's message bodies while it is being searched, so a typed
 * letter only looks the needle up instead of rewriting and walking every loaded body. It answers exactly like the
 * per-row comparison in [ChatListMessageSearch.isEligibleMatch] with whitespace normalized. Confined to the
 * composition that owns it.
 */
internal class LoadedBodySearch {
    private val bodies = HashMap<String, FoldedBody>()
    private var needle = FoldedNeedle("")

    /** Bodies prepared since this search opened, for tests. */
    var preparedBodies = 0
        private set

    /** Whether [plaintext], the displayed body of [messageIdHex], holds the lowercase [ciNeedle]. */
    fun matches(
        messageIdHex: String,
        plaintext: String,
        ciNeedle: String,
    ): Boolean {
        if (needle.lower != ciNeedle) needle = FoldedNeedle(ciNeedle)
        val known = bodies[messageIdHex]?.takeIf { it.plaintext == plaintext }
        return (known ?: prepare(messageIdHex, plaintext)).matches(needle)
    }

    /**
     * The web links in [document], the parsed body of [messageIdHex], in lowercase for comparison. They are collected
     * once while its body is kept.
     */
    fun webLinks(
        messageIdHex: String,
        document: MarkdownDocumentFfi,
    ): List<String> = bodies[messageIdHex]?.webLinks(document) ?: lowercaseWebLinks(document)

    /** Forgets every body outside [searchableIds], so paged-out, hidden, deleted and expired text is not kept. */
    fun retain(searchableIds: Set<String>) {
        bodies.keys.retainAll(searchableIds)
    }

    /** Forgets every body and the last needle, once no word is being searched for. */
    fun clear() {
        bodies.clear()
        needle = FoldedNeedle("")
    }

    /** Whether text of [messageIdHex] is still held, for tests. */
    fun holds(messageIdHex: String): Boolean = messageIdHex in bodies

    /** Keeps [plaintext] under [messageIdHex] in place of any older body it had. */
    private fun prepare(
        messageIdHex: String,
        plaintext: String,
    ): FoldedBody {
        preparedBodies += 1
        return FoldedBody(plaintext).also { bodies[messageIdHex] = it }
    }
}

/** A lowercase needle, with the whitespace-normalized form that ignores case letter by letter. */
private class FoldedNeedle(
    val lower: String,
) {
    val folded = foldLetters(lower.replace(WHITESPACE_RUN, " ").trim())
    val firstWord = folded.substringBefore(' ')
}

/** One displayed body in the two forms search compares, which differ for a few letters such as the dotted capital I. */
private class FoldedBody(
    val plaintext: String,
) {
    private val lower = plaintext.lowercase(Locale.ROOT)
    private val isAscii = plaintext.all { it.code < ASCII_END }
    private val folded by lazy(LazyThreadSafetyMode.NONE) { if (isAscii) lower else foldLetters(plaintext) }
    private val singleSpaced by lazy(LazyThreadSafetyMode.NONE) {
        if (isAscii && !hasWhitespaceToCollapse(folded)) folded else folded.replace(WHITESPACE_RUN, " ")
    }

    private var linkSource: MarkdownDocumentFfi? = null
    private var links = emptyList<String>()

    /** The links in [document], collected again only when the body was parsed again. */
    fun webLinks(document: MarkdownDocumentFfi): List<String> {
        if (linkSource !== document) {
            links = lowercaseWebLinks(document)
            linkSource = document
        }
        return links
    }

    /** Tries the cheapest form first; whitespace is collapsed only for a phrase whose first word is present. */
    fun matches(needle: FoldedNeedle): Boolean =
        when {
            needle.lower.isNotEmpty() && lower.contains(needle.lower) -> true
            needle.folded.isEmpty() || !folded.contains(needle.firstWord) -> false
            else -> needle.firstWord == needle.folded || singleSpaced.contains(needle.folded)
        }
}

/** The web links in [body] as search compares them, so a typed letter does not lowercase each one again. */
private fun lowercaseWebLinks(body: MarkdownDocumentFfi) = discoverableWebLinks(body).map { it.lowercase(Locale.ROOT) }

/** Maps each letter to the form in which String comparison that ignores case finds two letters equal. */
private fun foldLetters(text: String): String {
    val folded = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val letter = text.codePointAt(index)
        folded.appendCodePoint(Character.toLowerCase(Character.toUpperCase(letter)))
        index += Character.charCount(letter)
    }
    return folded.toString()
}

/** Whether ASCII [text] holds a control character or two spaces in a row, the only text collapsing would change. */
private fun hasWhitespaceToCollapse(text: String): Boolean = "  " in text || text.any { it < ' ' }

private const val ASCII_END = 0x80
private val WHITESPACE_RUN = Regex("\\s+")
