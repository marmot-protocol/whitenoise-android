// Mirrors MDK's tracking_links.rs function by function, so the two can be compared directly.
@file:Suppress("MagicNumber", "ReturnCount", "TooManyFunctions", "CyclomaticComplexMethod", "ComplexCondition")

package dev.ipf.whitenoise.android.core

import java.io.ByteArrayOutputStream

/** One link whose tracking parameters were removed. */
internal data class CleanedTrackingLink(
    /** The link as it appeared in the input. */
    val original: String,
    /** The link as it appears in [TrackingLinkCleanup.text]. */
    val cleaned: String,
)

/** The result of [cleanTrackingLinks]. */
internal data class TrackingLinkCleanup(
    /** The input with tracking parameters removed; equal to the input when [links] is empty. */
    val text: String,
    /** The changed links, in text order. */
    val links: List<CleanedTrackingLink>,
)

/**
 * Removes well-known tracking parameters from the `http(s)://` and bare `www.` links in [text].
 *
 * Temporary Kotlin mirror of MDK's `clean_tracking_links` (marmot-app `tracking_links.rs`), which owns the
 * rules. Replace this function with the MarmotKit `cleanTrackingLinks` export once a release carries it
 * (marmot-protocol/mdk#2790); [TrackingLinkCleanupTest] ports MDK's unit tests so the two stay identical.
 *
 * A query component is removed only when its key matches the global list or the list for the link's host.
 * Everything else, including other parameters, the path, the fragment and the surrounding text, is kept as is.
 * Links that look signed are left alone. The transform is idempotent.
 */
internal fun cleanTrackingLinks(text: String): TrackingLinkCleanup {
    val out = StringBuilder(text.length)
    val links = mutableListOf<CleanedTrackingLink>()
    var copied = 0
    var pos = 0
    while (true) {
        val start = nextLinkStart(text, pos)
        if (start < 0) break
        val (end, trimmedEnd) = linkEnd(text, start)
        val cleaned = cleanLink(text.substring(start, end), end - trimmedEnd)
        if (cleaned != null) {
            out.append(text, copied, start).append(cleaned)
            copied = end
            links +=
                CleanedTrackingLink(
                    original = text.substring(start, trimmedEnd),
                    cleaned = cleaned.removeSuffix(text.substring(trimmedEnd, end)),
                )
        }
        pos = maxOf(end, start + 1)
    }
    if (links.isEmpty()) return TrackingLinkCleanup(text, links)
    out.append(text, copied, text.length)
    return TrackingLinkCleanup(out.toString(), links)
}

/** Keys removed from every host. Entries ending in `_` match as prefixes. */
private val GLOBAL_KEYS =
    listOf(
        "utm_",
        "fbclid",
        "gclid",
        "gclsrc",
        "dclid",
        "gbraid",
        "wbraid",
        "msclkid",
        "twclid",
        "ttclid",
        "li_fat_id",
        "igshid",
        "mc_cid",
        "mc_eid",
        "yclid",
        "_hsenc",
        "_hsmi",
        "mkt_tok",
    )

/** Keys removed only on the listed hosts and their subdomains. */
private val HOST_KEYS: List<Pair<List<String>, List<String>>> =
    listOf(
        listOf("youtube.com", "youtu.be") to listOf("si", "feature"),
        listOf("x.com", "twitter.com") to listOf("s", "t", "ref_src", "ref_url"),
        listOf("instagram.com") to listOf("igsh"),
        listOf("facebook.com", "fb.watch") to listOf("mibextid", "rdid"),
        listOf("tiktok.com") to listOf("_t", "_r", "is_from_webapp", "sender_device"),
        listOf("spotify.com") to listOf("si"),
        listOf("linkedin.com") to listOf("trk", "trackingid", "lipi"),
        listOf("reddit.com") to listOf("share_id", "rdt"),
    )

/** Keys that mark a signed URL. Such links are never changed. */
private val SIGNATURE_KEYS = setOf("x-amz-signature", "x-goog-signature", "signature", "sig")

private val LINK_PREFIXES = listOf("https://", "http://", "www.")

/** The index of the next `http://`, `https://` or `www.` that starts a word, at or after [from], or -1. */
private fun nextLinkStart(
    text: String,
    from: Int,
): Int {
    for (i in from until text.length) {
        val starts = LINK_PREFIXES.any { startsWithAsciiIgnoreCase(text, i, it) }
        if (starts && (i == 0 || !isWordChar(text[i - 1]))) return i
    }
    return -1
}

private fun isWordChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "/.@"

private fun startsWithAsciiIgnoreCase(
    text: String,
    at: Int,
    prefix: String,
): Boolean = text.length - at >= prefix.length && prefix.indices.all { asciiLower(text[at + it]) == prefix[it] }

private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') c + ('a' - 'A') else c

/** Unicode White_Space, the set Rust's `char::is_whitespace` uses; Kotlin's own differs at a few code points. */
private val UNICODE_WHITESPACE: Set<Int> =
    ((0x09..0x0D) + (0x2000..0x200A) + listOf(0x20, 0x85, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000)).toSet()

private fun isUnicodeWhitespace(c: Char): Boolean = c.code in UNICODE_WHITESPACE

/**
 * The end of the link token that starts at [start], and the end of the link once trailing sentence punctuation
 * is set aside.
 *
 * A `<...>` autolink runs to its closing `>` and keeps every character. Otherwise the token stops at whitespace,
 * `<`, `>`, `"`, a backtick, or a closing parenthesis or bracket it did not open, so Markdown around a link stays
 * outside it. Trailing `.,;:!?'`, non-ASCII punctuation such as `。`, `”` or `）`, and a trailing `*`, `_` or `~`
 * that also opens the link, as in `*https://...*`, are punctuation.
 */
private fun linkEnd(
    text: String,
    start: Int,
): Pair<Int, Int> {
    val opener = if (start > 0) text[start - 1] else null
    if (opener == '<') {
        var end = start
        while (end < text.length && text[end] != '>' && text[end] != '<' && !isUnicodeWhitespace(text[end])) end++
        return end to end
    }
    var parens = 0
    var brackets = 0
    var end = start
    while (end < text.length) {
        val c = text[end]
        val stop =
            when {
                c == '(' -> false.also { parens++ }
                c == '[' -> false.also { brackets++ }
                c == ')' && parens > 0 -> false.also { parens-- }
                c == ']' && brackets > 0 -> false.also { brackets-- }
                c == ')' || c == ']' || c == '<' || c == '>' || c == '"' || c == '`' -> true
                else -> isUnicodeWhitespace(c)
            }
        if (stop) break
        end++
    }
    var trimmedEnd = end
    while (trimmedEnd > start) {
        val cp = text.codePointBefore(trimmedEnd)
        val c = text[trimmedEnd - 1]
        val punctuation = c in ".,;:!?'" || (cp >= 0x80 && !isUnicodeAlphanumeric(cp)) || (c in "*_~" && opener == c)
        if (punctuation) trimmedEnd -= Character.charCount(cp) else break
    }
    return end to trimmedEnd
}

/** Rust's `char::is_alphanumeric`: the Unicode Alphabetic property or a numeric general category. */
private fun isUnicodeAlphanumeric(cp: Int): Boolean =
    Character.isAlphabetic(cp) ||
        when (Character.getType(cp).toByte()) {
            Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
            else -> false
        }

/**
 * The replacement for a link token, or null when nothing should change.
 *
 * Parameters are matched in the whole token, so a key never changes meaning when punctuation follows it. When the
 * last parameter is removed, the token's [suffixLength] chars of trailing punctuation are kept after the link.
 */
private fun cleanLink(
    link: String,
    suffixLength: Int,
): String? {
    val queryStart = link.indexOf('?')
    if (queryStart < 0) return null
    val queryEnd = link.indexOf('#').let { if (it < 0) link.length else it }
    if (queryEnd < queryStart) return null
    val host = hostOf(link.substring(0, queryStart)) ?: return null
    val components = link.substring(queryStart + 1, queryEnd).split('&')
    val keys = components.map(::decodedKey)
    if (keys.any { it in SIGNATURE_KEYS }) return null
    val hostKeys = HOST_KEYS.filter { (hosts, _) -> hosts.any { hostMatches(host, it) } }.flatMap { it.second }
    val removed = keys.map { isTrackingKey(it, hostKeys) }
    if (true !in removed) return null
    val kept = components.filterIndexed { i, _ -> !removed[i] }
    return buildString {
        append(link, 0, queryStart)
        if (kept.any { it.isNotEmpty() }) append('?').append(kept.joinToString("&"))
        append(link, queryEnd, link.length)
        if (queryEnd == link.length && removed.last()) append(link, link.length - suffixLength, link.length)
    }
}

private fun isTrackingKey(
    key: String,
    hostKeys: List<String>,
): Boolean =
    GLOBAL_KEYS.any { if (it.endsWith('_')) key.length > it.length && key.startsWith(it) else key == it } ||
        key in hostKeys

/** The lowercased host of a link up to its query, without a leading `http(s)://`, user info, port or trailing dot. */
private fun hostOf(beforeQuery: String): String? {
    val scheme = listOf("https://", "http://").firstOrNull { startsWithAsciiIgnoreCase(beforeQuery, 0, it) }
    val afterScheme = if (scheme == null) beforeQuery else beforeQuery.substring(scheme.length)
    val hostPort = afterScheme.substringBefore('/').substringAfterLast('@')
    val host = hostPort.substringBefore(':').trimEnd('.')
    return host.takeIf { it.isNotEmpty() }?.map(::asciiLower)?.joinToString("")
}

private fun hostMatches(
    host: String,
    domain: String,
): Boolean = host == domain || (host.endsWith(domain) && host.dropLast(domain.length).endsWith('.'))

/** The component's key, percent-decoded and lowercased. Invalid escapes stay literal, so they never match. */
private fun decodedKey(component: String): String {
    val raw = component.substringBefore('=').toByteArray(Charsets.UTF_8)
    val key = ByteArrayOutputStream(raw.size)
    var i = 0
    while (i < raw.size) {
        val hi = if (raw[i] == '%'.code.toByte() && i + 2 < raw.size) hexValue(raw[i + 1]) else -1
        val lo = if (hi >= 0) hexValue(raw[i + 2]) else -1
        if (hi >= 0 && lo >= 0) {
            key.write(hi * 16 + lo)
            i += 3
        } else {
            key.write(raw[i].toInt())
            i++
        }
    }
    return String(key.toByteArray(), Charsets.UTF_8).map(::asciiLower).joinToString("")
}

private fun hexValue(b: Byte): Int = if (b >= 0) Character.digit(b.toInt(), 16) else -1
