package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles

private const val ASCII_LIMIT = 0x7F

// Only a scheme at the very start counts. A scheme-less `www.` link can carry `://` later in its path or query.
private val AutolinkSchemePrefix = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

/**
 * True when the host of a typed http(s) autolink contains non-ASCII characters. The opened
 * destination is the punycode form, so the visible Unicode host can be a homoglyph of another
 * host (`https://аpple.com` with a Cyrillic а). Such taps go through the same confirmation
 * dialog as spoofable labeled links, which shows the real destination.
 */
internal fun markdownAutolinkHostIsNonAscii(typed: String): Boolean {
    val trimmed = typed.trim()
    val afterScheme = AutolinkSchemePrefix.find(trimmed)?.let { trimmed.substring(it.range.last + 1) } ?: trimmed
    val authority = afterScheme.takeWhile { it != '/' && it != '?' && it != '#' }
    return authority.any { it.code > ASCII_LIMIT }
}

/** Direct-open annotation for an autolink, or the confirm annotation when its typed host is non-ASCII. */
internal fun markdownAutolinkAnnotation(
    parsedLink: ParsedOpenableMarkdownLink,
    typed: String,
    linkStyle: SpanStyle,
    listener: LinkInteractionListener?,
): LinkAnnotation {
    val styles = TextLinkStyles(style = linkStyle)
    return if (parsedLink.effectiveAuthority != null && markdownAutolinkHostIsNonAscii(typed)) {
        LinkAnnotation.Clickable(CONFIRM_LINK_TAG_PREFIX + parsedLink.destination, styles, listener)
    } else {
        LinkAnnotation.Url(parsedLink.destination, styles, listener)
    }
}
