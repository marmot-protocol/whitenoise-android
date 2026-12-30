package dev.ipf.whitenoise.android.ui.conversation.media

/**
 * Follows HTML byte by byte, only to tell where a picture address may stand: at the start of an attribute value or in
 * a CSS `url()`. Text, scripts, comments and attributes that hold words are never such a place, so an address written
 * about there stays as it is. This decides nothing about what the page may contain.
 */
internal class HtmlAddressScanner {
    private enum class State { TEXT, OPENED, DECLARATION, TAG, ATTRIBUTES, EQUALS, VALUE, RAW }

    private var state = State.TEXT

    // The name of the tag or attribute being read, cut off when it is longer than any that matters here.
    private val name = StringBuilder()
    private var nameEnded = false
    private var tag = ""
    private var closing = false

    // Whether the last byte was the `/` that makes an element empty, which only drawings and formulas have.
    private var slash = false
    private var drawings = 0

    // Markup in a comment is followed too, because the page's author may have switched it off that way.
    private var commented = false
    private var dashes = 0

    // The value being read: whether it holds words or one plain address, its quote or 0, and whether only spaces came.
    private var words = false
    private var plainAddress = false
    private var delimiter = 0
    private var blank = true

    // How the content of an element without markup ends, and how much of that was just read.
    private var rawEnd = ""
    private var rawMatched = 0

    private val url = CssUrl()

    // How the last address that could begin was enclosed.
    private var inUrl = false
    private var urlQuote = 0

    /** True when an address may begin with the next byte. */
    val opens: Boolean
        get() =
            when (state) {
                State.EQUALS -> !words
                State.VALUE -> !words && (blank || url.open && !plainAddress)
                State.RAW -> tag == STYLE && url.open
                else -> false
            }

    /** True when the address stands in a `url()` whose quotes are written as entities, as in a style attribute. */
    val quotedByEntity get() = inUrl && urlQuote == '&'.code

    /** True when an address that began in this place ends before [byte], whatever came between. */
    fun ends(byte: Int): Boolean =
        when {
            commented && byte == '-'.code -> true
            state == State.RAW && byte == '<'.code -> true
            state == State.VALUE && endsValue(byte) -> true
            !inUrl -> false
            urlQuote == 0 || quotedByEntity -> byte == ')'.code
            else -> byte == urlQuote
        }

    /** Takes the next [byte]. The data of an address that was found is left out. */
    fun accept(byte: Int) {
        if (opens) {
            inUrl = url.open
            urlQuote = url.quote
        }
        if (commented && closesComment(byte)) return
        when (state) {
            State.TEXT -> if (byte == '<'.code) opened(byte)
            State.OPENED -> opened(byte)
            State.DECLARATION -> declaration(byte)
            State.TAG, State.ATTRIBUTES -> attributes(byte)
            State.EQUALS -> beforeValue(byte)
            State.VALUE -> value(byte)
            State.RAW -> raw(byte)
        }
    }

    /** Ends the comment, and any markup left open in it, at `-->` or `--!>`. */
    private fun closesComment(byte: Int): Boolean {
        val closes = byte == '>'.code && dashes >= 2
        when {
            byte == '-'.code -> dashes++
            byte != '!'.code || dashes < 2 -> dashes = 0
        }
        if (closes) {
            commented = false
            state = State.TEXT
        }
        return closes
    }

    /** Starts at a `<`, then tells a tag from a declaration and from plain text. */
    private fun opened(byte: Int) {
        when {
            isLetter(byte) -> {
                state = State.TAG
                nameEnded = false
                name.append(lowerAscii(byte).toChar())
            }
            byte == '<'.code -> {
                state = State.OPENED
                closing = false
                name.clear()
            }
            byte == '/'.code && !closing -> closing = true
            byte == '!'.code && !closing -> state = State.DECLARATION
            byte == '?'.code || (closing && byte != '>'.code) -> {
                state = State.DECLARATION
                name.append("??")
            }
            else -> state = State.TEXT
        }
    }

    /** Skips a declaration up to its `>`, unless it begins a comment. */
    private fun declaration(byte: Int) {
        if (name.length < COMMENT.length) name.append(byte.toChar())
        if (byte == '>'.code) state = State.TEXT
        if (state == State.DECLARATION && name.contentEquals(COMMENT)) {
            commented = true
            dashes = 2
            state = State.TEXT
        }
    }

    /** Reads the name of a tag or attribute. */
    private fun attributes(byte: Int) {
        val separates = isHtmlSpace(byte) || byte == '/'.code
        if (state == State.TAG && (separates || byte == '>'.code)) {
            tag = name.toString()
            name.clear()
            state = State.ATTRIBUTES
        }
        when {
            byte == '>'.code -> endTag()
            byte == '='.code && name.isNotEmpty() -> {
                words = name.holdsWords()
                plainAddress = name.contentEquals("href") || name.contentEquals("src")
                state = State.EQUALS
            }
            separates -> nameEnded = true
            else -> {
                if (nameEnded) name.clear()
                nameEnded = false
                if (name.length < MAX_NAME) name.append(lowerAscii(byte).toChar())
            }
        }
        slash = byte == '/'.code
    }

    /** Waits for the value after an `=`. */
    private fun beforeValue(byte: Int) {
        if (byte == '>'.code) return endTag()
        if (isHtmlSpace(byte)) return
        val quoted = byte == '"'.code || byte == '\''.code
        state = State.VALUE
        delimiter = if (quoted) byte else 0
        blank = true
        url.reset()
        if (!quoted) value(byte)
    }

    /** True when [byte] is no longer part of the value. */
    private fun endsValue(byte: Int) = if (delimiter == 0) isHtmlSpace(byte) || byte == '>'.code else byte == delimiter

    /** Follows the value up to its end. */
    private fun value(byte: Int) {
        if (endsValue(byte)) {
            state = State.ATTRIBUTES
            name.clear()
            if (byte == '>'.code && delimiter == 0) endTag()
        } else {
            blank = blank && isHtmlSpace(byte)
            url.accept(byte)
        }
    }

    /** Goes on with text after a tag, or with the content of an element that holds no markup. */
    private fun endTag() {
        val raw = if (drawings > 0) !slash && tag in rawDrawingTags else tag in rawTags
        state = if (raw && !closing) State.RAW else State.TEXT
        if (tag in drawingTags && !slash) drawings = if (closing) maxOf(drawings - 1, 0) else drawings + 1
        rawEnd = "</$tag"
        rawMatched = 0
        url.reset()
    }

    /** Skips content without markup up to its end tag. */
    private fun raw(byte: Int) {
        url.accept(byte)
        val complete = rawMatched == rawEnd.length
        when {
            complete && (isHtmlSpace(byte) || byte == '/'.code || byte == '>'.code) -> {
                closing = true
                name.clear()
                state = State.ATTRIBUTES
                attributes(byte)
            }
            !complete && lowerAscii(byte) == rawEnd[rawMatched].code -> rawMatched++
            else -> rawMatched = if (byte == '<'.code) 1 else 0
        }
    }

    private companion object {
        const val COMMENT = "--"
        const val STYLE = "style"
        const val MAX_NAME = 16
        val drawingTags = setOf("svg", "math")
        val rawDrawingTags = setOf(STYLE, "script")
        val rawTags = rawDrawingTags + setOf("title", "textarea", "xmp", "iframe", "noembed", "noframes")
    }
}

/** Finds the place in CSS right after `url(` and its quote, if it has one. */
private class CssUrl {
    private var matched = 0
    private var entity = ""

    /** The quote, `&` when it is written as an entity, or 0. */
    var quote = 0
        private set

    /** True when an address may begin with the next byte. */
    val open get() = matched == START.length && entity.isEmpty()

    /** Starts again with other text. */
    fun reset() {
        matched = 0
        quote = 0
        entity = ""
    }

    /** Takes the next [byte]. */
    fun accept(byte: Int) {
        val lower = lowerAscii(byte)
        when {
            matched < START.length -> if (lower == START[matched].code) matched++ else restart(lower)
            isHtmlSpace(byte) && entity.isEmpty() -> Unit
            quote != 0 -> restart(lower)
            byte == '"'.code || byte == '\''.code -> quote = byte
            else -> quoteEntity(lower)
        }
    }

    /** Follows a quote written as an entity. */
    private fun quoteEntity(byte: Int) {
        entity += byte.toChar()
        if (entity in quoteEntities) {
            quote = '&'.code
            entity = ""
        } else if (quoteEntities.none { it.startsWith(entity) }) {
            restart(byte)
        }
    }

    /** Looks for the next `url(`, of which [byte] may already be the start. */
    private fun restart(byte: Int) {
        reset()
        if (byte == START[0].code) matched = 1
    }

    private companion object {
        const val START = "url("
        val quoteEntities = setOf("&quot;", "&apos;", "&#34;", "&#39;", "&#x22;", "&#x27;")
    }
}

/** The lower-case form of an ASCII letter, or [byte] itself. */
internal fun lowerAscii(byte: Int) = if (byte in 'A'.code..'Z'.code) byte + ('a' - 'A') else byte

/** True for the spaces and line breaks of HTML, which a browser also removes from base64 data. */
internal fun isHtmlSpace(byte: Int) = byte == ' '.code || byte in '\t'.code..'\r'.code && byte != VERTICAL_TAB

/** True for the name of an attribute that holds words for people, never an address. */
private fun CharSequence.holdsWords() = contentEquals("alt") || contentEquals("title") || startsWith("aria-")

/** True for an ASCII letter. */
private fun isLetter(byte: Int) = lowerAscii(byte) in 'a'.code..'z'.code

private const val VERTICAL_TAB = 0x0b
