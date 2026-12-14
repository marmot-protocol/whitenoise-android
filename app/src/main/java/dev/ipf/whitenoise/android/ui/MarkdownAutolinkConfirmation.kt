package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi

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

/** An Android host check can require confirmation in addition to MDK’s reasons. */
internal fun markdownAutolinkAnnotation(
    parsedLink: ParsedOpenableMarkdownLink,
    inline: MarkdownInlineFfi.Autolink,
    linkStyle: SpanStyle,
    listener: LinkInteractionListener?,
): LinkAnnotation {
    val styles = TextLinkStyles(style = linkStyle)
    val verdict = inline.verdict as MarkdownLinkVerdictFfi.External
    val nonAscii = parsedLink.effectiveAuthority != null && markdownAutolinkHostIsNonAscii(inline.url)
    return if (verdict.confirmationReasons.isNotEmpty() || nonAscii) {
        confirmedLinkAnnotation(parsedLink.destination, styles, listener, verdict)
    } else {
        LinkAnnotation.Url(parsedLink.destination, styles, listener)
    }
}
