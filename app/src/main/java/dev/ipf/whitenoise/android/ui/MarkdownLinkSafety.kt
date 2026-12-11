package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.core.ProfileSanitizer
import java.net.URI
import java.util.Locale

// Domain-shaped token inside a link label: two or more dot-separated parts
// with a final part of >=2 chars containing at least one ASCII letter (catching
// both standard TLDs and alphanumeric lookalikes such as `apple.com1` or
// punycode `xn--...`), or an IPv4 literal, optionally followed by `:port`.
// Uses ASCII-alphanumeric lookarounds instead of `\b` so punctuation boundaries
// such as underscores (`_apple.com`, `apple.com_`) or hyphens (`-apple.com`,
// `apple.com-`) cannot hide a host token while keeping internal hyphens intact
// (`x-apple.com`). Deliberately loose — a dotted label that merely looks like a
// host still confirms; only labels with no URL-like content at all skip the dialog.
private val LABEL_HOST_TOKEN =
    Regex(
        "(?i)(?<![a-z0-9])((?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+" +
            "(?=[a-z0-9-]*[a-z])[a-z0-9][a-z0-9-]*[a-z0-9])(?![a-z0-9])(?::(\\d+))?",
    )
private val LABEL_IPV4_TOKEN =
    Regex("(?<![0-9])(\\d{1,3}(?:\\.\\d{1,3}){3})(?![0-9])(?::(\\d+))?")
private val LABEL_SCHEME_TOKEN = Regex("(?i)(?<![a-z0-9])([a-z][a-z0-9+.-]*)://([^\\s/?#]*)")
private val STRICT_URL_AUTHORITY =
    Regex("(?i)^([a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*)(?::(\\d+))?$")

// IPv6 shapes: full form (three-plus hex groups), "::" compressions, and
// bracketed literals. Not parsed for comparison — presence alone confirms;
// a code-snippet false positive only costs one dialog, the safe direction.
private val LABEL_IPV6_TOKEN =
    Regex(
        "(?i)(?:(?<![0-9a-f])[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){2,}(?![0-9a-f])|" +
            "[0-9a-f]{0,4}::[0-9a-f:]*[0-9a-f]|\\[[0-9a-f:.]+\\])",
    )

// ASCII `.` and Unicode dot-like characters (U+3002 IDEOGRAPHIC FULL STOP,
// U+FF0E FULLWIDTH FULL STOP, U+FF61 HALFWIDTH IDEOGRAPHIC FULL STOP,
// U+2024 ONE DOT LEADER, U+FE52 SMALL FULL STOP, U+2027 HYPHENATION POINT,
// U+00B7 MIDDLE DOT, U+22C5 DOT OPERATOR) whenever flanked on both sides by
// non-ASCII-whitespace characters. Only plain ASCII whitespace or a string
// boundary exempts a dot, so spaced separators like "Docs · API" and trailing
// punctuation like "Read our café." skip confirmation while host lookalikes
// like "bank·example" or symbol-flanked dots keep confirming.
private val DOT_CONFUSABLE_BETWEEN_NON_WHITESPACE =
    Regex("[^ \\t\\r\\n][.\\u3002\\uFF0E\\uFF61\\u2024\\uFE52\\u2027\\u00B7\\u22C5][^ \\t\\r\\n]")

private const val ASCII_MAX_CODE = 0x7F
private const val ZERO_WIDTH_NON_JOINER = 0x200C
private const val ZERO_WIDTH_JOINER = 0x200D
private const val VARIATION_SELECTOR_START = 0xFE00
private const val VARIATION_SELECTOR_END = 0xFE0F
private const val MONGOLIAN_FVS_START = 0x180B
private const val MONGOLIAN_FVS_END = 0x180D
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val MAX_TCP_PORT = 65_535

// The token patterns backtrack, so their cost grows with the square of the label. Plain-word labels
// are far shorter; a longer label keeps the dialog without being scanned.
private const val MAX_CLASSIFIED_LABEL_LENGTH = 512

private data class DestinationAuthority(
    val scheme: String,
    val normalizedHost: String,
    val effectivePort: Int,
    val usesNonDefaultPort: Boolean,
)

private data class LabelAuthorityToken(
    val normalizedHost: String,
    val explicitPortText: String?,
)

/**
 * Whether a labeled markdown link must route through the destination
 * confirmation dialog (#273): true when the visible [labelText] carries
 * host-, scheme-, or port-shaped content that does not match [destination], or
 * when [destination] uses a non-default port not shown in the label. A label
 * with no URL-like content pointing to a default-port http(s) destination skips
 * the dialog. Non-http(s) destinations (mailto) keep confirming — an
 * address-shaped label can misrepresent those too, and they're rare.
 */
internal fun shouldConfirmMarkdownLink(
    labelText: String,
    destination: String,
): Boolean = labelText.length > MAX_CLASSIFIED_LABEL_LENGTH || labelMayMisrepresent(labelText, destination)

/** Checks whether [labelText] can misrepresent [destination]'s scheme, host, or port. */
private fun labelMayMisrepresent(
    labelText: String,
    destination: String,
): Boolean {
    val dest = parseDestinationAuthority(destination) ?: return true
    // Compare what the USER SEES, not the raw tokens: rendering strips bidi
    // and invisible default-ignorable characters, so the scan must run on the
    // same sanitized text — otherwise a zero-width character inside
    // "bank.example" hides the host from the regex while the rendered label
    // still reads as the host (fail-open). A label whose sanitized form
    // differs from the raw text was carrying exactly such characters inside
    // a link label: treat it as spoof-shaped outright.
    val visibleLabel = ProfileSanitizer.stripUnsafe(labelText)
    val deobfuscated = stripJoinersAndFormatChars(visibleLabel)
    return if (visibleLabel != labelText ||
        hasIncomparableLabelAuthority(visibleLabel) ||
        hasIncomparableLabelAuthority(deobfuscated)
    ) {
        true
    } else {
        val schemeScan = scanLabelSchemes(deobfuscated, dest)
        val labelTokens = extractLabelAuthorityTokens(deobfuscated) + schemeScan.authorityTokens
        val hiddenJoinerInUrl =
            deobfuscated != visibleLabel &&
                (schemeScan.hasAnyScheme || labelTokens.isNotEmpty() || "://" in deobfuscated)
        hiddenJoinerInUrl ||
            schemeScan.mismatchOrUnparseable ||
            hasHostOrPortMismatch(labelTokens, dest)
    }
}

private data class LabelSchemeScan(
    val hasAnyScheme: Boolean,
    val mismatchOrUnparseable: Boolean,
    val authorityTokens: List<LabelAuthorityToken>,
)

/**
 * Scans `scheme://authority` occurrences in [label]. Any mismatched scheme or empty/unparseable
 * authority (such as embedded userinfo or trailing underscores like `https://apple.com_`) fails
 * closed; otherwise the parsed single- or multi-label authority is checked against [dest].
 */
private fun scanLabelSchemes(
    label: String,
    dest: DestinationAuthority,
): LabelSchemeScan {
    val matches = LABEL_SCHEME_TOKEN.findAll(label).toList()
    if (matches.isEmpty()) {
        return LabelSchemeScan(
            hasAnyScheme = false,
            mismatchOrUnparseable = false,
            authorityTokens = emptyList(),
        )
    }
    val tokens = ArrayList<LabelAuthorityToken>(matches.size)
    var mismatchOrUnparseable = false
    for (match in matches) {
        val scheme = match.groupValues[1].lowercase(Locale.ROOT)
        val authority = match.groupValues[2]
        val parsed = STRICT_URL_AUTHORITY.matchEntire(authority)
        if (scheme != dest.scheme || parsed == null) {
            mismatchOrUnparseable = true
        } else {
            tokens +=
                LabelAuthorityToken(
                    normalizedHost = parsed.groupValues[1].lowercase(Locale.ROOT).removePrefix("www."),
                    explicitPortText = parsed.groupValues[2].takeIf(String::isNotEmpty),
                )
        }
    }
    return LabelSchemeScan(
        hasAnyScheme = true,
        mismatchOrUnparseable = mismatchOrUnparseable,
        authorityTokens = tokens,
    )
}

/**
 * Strips joiners (ZWNJ/ZWJ), remaining Unicode format characters, and variation selectors so
 * zero-width-split schemes or hosts such as `http\u200C://localhost` cannot evade token scanning.
 */
private fun stripJoinersAndFormatChars(value: String): String =
    buildString(value.length) {
        value.codePoints().forEach { cp ->
            val type = Character.getType(cp)
            val ignorable =
                cp == ZERO_WIDTH_NON_JOINER ||
                    cp == ZERO_WIDTH_JOINER ||
                    type == Character.FORMAT.toInt() ||
                    cp in VARIATION_SELECTOR_START..VARIATION_SELECTOR_END ||
                    cp in MONGOLIAN_FVS_START..MONGOLIAN_FVS_END
            if (!ignorable) appendCodePoint(cp)
        }
    }

/** True when [visibleLabel] contains non-ASCII dot confusables (IDN lookalikes) or IPv6 literals. */
private fun hasIncomparableLabelAuthority(visibleLabel: String): Boolean {
    val idnShapedLabel =
        visibleLabel.any { it.code > ASCII_MAX_CODE } &&
            DOT_CONFUSABLE_BETWEEN_NON_WHITESPACE.containsMatchIn(visibleLabel)
    return idnShapedLabel || LABEL_IPV6_TOKEN.containsMatchIn(visibleLabel)
}

/** Parses http(s) scheme, normalized host, and port metadata from [destination], or null if non-http(s)/malformed. */
private fun parseDestinationAuthority(destination: String): DestinationAuthority? {
    val uri = runCatching { URI(destination) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val defaultPort = defaultPortForScheme(scheme)
    val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
    val portValid = uri.port == -1 || uri.port in 0..MAX_TCP_PORT
    return if (defaultPort == null || host.isNullOrBlank() || !portValid) {
        null
    } else {
        val explicitPort = uri.port.takeIf { it >= 0 }
        DestinationAuthority(
            scheme = requireNotNull(scheme),
            normalizedHost = host,
            effectivePort = explicitPort ?: defaultPort,
            usesNonDefaultPort = explicitPort != null && explicitPort != defaultPort,
        )
    }
}

/** Extracts domain-shaped and IPv4 authority tokens (with optional explicit port) from [visibleLabel]. */
private fun extractLabelAuthorityTokens(visibleLabel: String): List<LabelAuthorityToken> =
    (LABEL_HOST_TOKEN.findAll(visibleLabel) + LABEL_IPV4_TOKEN.findAll(visibleLabel))
        .map { match ->
            LabelAuthorityToken(
                normalizedHost = match.groupValues[1].lowercase(Locale.ROOT).removePrefix("www."),
                explicitPortText = match.groupValues[2].takeIf(String::isNotEmpty),
            )
        }.toList()

/**
 * Requires exact normalized host match (allowing only `www.` prefix equivalence) and matching ports.
 * Any explicit label port must equal [dest]'s effective port; omitting a port when [dest] uses a
 * non-default port also confirms.
 */
private fun hasHostOrPortMismatch(
    labelTokens: List<LabelAuthorityToken>,
    dest: DestinationAuthority,
): Boolean {
    val hostMismatch = labelTokens.any { token -> token.normalizedHost != dest.normalizedHost }
    val portMismatch =
        if (labelTokens.isEmpty()) {
            dest.usesNonDefaultPort
        } else {
            labelTokens.any { token -> tokenPortMismatches(token.explicitPortText, dest) }
        }
    return hostMismatch || portMismatch
}

/** True when a label token's explicit or omitted port disagrees with [dest]'s effective port. */
private fun tokenPortMismatches(
    explicitPortText: String?,
    dest: DestinationAuthority,
): Boolean =
    if (explicitPortText != null) {
        explicitPortText.toIntOrNull()?.takeIf { it in 0..MAX_TCP_PORT } != dest.effectivePort
    } else {
        dest.usesNonDefaultPort
    }

/** Returns the default TCP port for `http` or `https`, or null for unsupported schemes. */
private fun defaultPortForScheme(scheme: String?): Int? =
    when (scheme) {
        "http" -> HTTP_DEFAULT_PORT
        "https" -> HTTPS_DEFAULT_PORT
        else -> null
    }
