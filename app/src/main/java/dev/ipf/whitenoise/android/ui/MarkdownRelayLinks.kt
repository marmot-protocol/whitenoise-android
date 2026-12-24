package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi

// A `ws://` or `wss://` relay address (#4953). MDK keeps these links inert, so the tag never reaches an opener:
// a tap, a long press and the accessibility action all copy the canonical address, and nothing connects to it.
internal const val RELAY_LINK_TAG_PREFIX = "relay-link:"

/** A copy-only link to [address], highlighted like any other link. */
internal fun relayLinkAnnotation(
    address: String,
    style: SpanStyle,
    listener: LinkInteractionListener?,
): LinkAnnotation.Clickable = LinkAnnotation.Clickable(RELAY_LINK_TAG_PREFIX + address, TextLinkStyles(style), listener)

/**
 * Appends an autolink that does not open as the text the sender typed. When MDK keeps it inert and it is a relay
 * address, that text becomes a copy-only link; anything else stays plain text.
 */
internal fun AnnotatedString.Builder.appendRelayAutolinkOrText(
    autolink: MarkdownInlineFfi.Autolink,
    style: SpanStyle,
    listener: LinkInteractionListener?,
) {
    val text = markdownSafeDisplayText(autolink.url, Int.MAX_VALUE)
    val relay =
        markdownRelayAddress(autolink.url, autolink.classification)
            ?.takeIf { autolink.verdict == MarkdownLinkVerdictFfi.Inert }
    if (relay == null) {
        append(text)
    } else {
        withLink(relayLinkAnnotation(relay, style, listener)) { append(text) }
    }
}

/**
 * The destination a long press or the copy accessibility action copies for a rendered link, checked again from its
 * tag: the canonical web or mail address, the app's own link, or a relay address. Null for anything else.
 */
internal fun markdownLinkDestination(annotation: LinkAnnotation): String? =
    when (annotation) {
        is LinkAnnotation.Url -> parsedOpenableMarkdownLink(annotation.url)?.destination
        is LinkAnnotation.Clickable ->
            when {
                annotation.tag.startsWith(CONFIRM_LINK_TAG_PREFIX) ->
                    parsedOpenableMarkdownLink(annotation.tag.removePrefix(CONFIRM_LINK_TAG_PREFIX))?.destination
                annotation.tag.startsWith(APP_LINK_TAG_PREFIX) ->
                    inAppMarkdownLink(annotation.tag.removePrefix(APP_LINK_TAG_PREFIX))
                annotation.tag.startsWith(RELAY_LINK_TAG_PREFIX) ->
                    markdownRelayAddress(
                        annotation.tag.removePrefix(RELAY_LINK_TAG_PREFIX),
                        MarkdownLinkDestinationKindFfi.WEB,
                    )
                else -> null
            }
        else -> null
    }
