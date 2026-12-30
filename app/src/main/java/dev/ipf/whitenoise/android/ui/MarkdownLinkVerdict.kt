package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.core.ProfileLink

/** The verdict owns routing. Android can refuse an unsupported target but cannot change its route. */
internal fun MarkdownLinkVerdictFfi.externalTarget(classification: MarkdownLinkDestinationKindFfi) =
    (this as? MarkdownLinkVerdictFfi.External)?.let { classifiedOpenableMarkdownLink(it.url, classification) }

/** A native internal destination must also be a route that this build can handle locally. */
internal fun MarkdownLinkVerdictFfi.inAppTarget(classification: MarkdownLinkDestinationKindFfi) =
    (this as? MarkdownLinkVerdictFfi.InApp)?.let {
        val target = it.url
        val profile = target.startsWith("nostr:", ignoreCase = true) || target.startsWith("npub1")
        if (classification == MarkdownLinkDestinationKindFfi.NOSTR && profile) {
            ProfileLink.parse(target)?.uri
        } else {
            classifiedInAppMarkdownLink(it.url, classification)
        }
    }

/**
 * Keep the verdict with this particular tap, even if another link has the same URL and a different label.
 * The tag stays a plain destination for copy and accessibility actions.
 */
private class ConfirmingLinkListener(
    val verdict: MarkdownLinkVerdictFfi.External,
    delegate: LinkInteractionListener,
) : LinkInteractionListener by delegate

/** Reads the disclosure for the tapped occurrence without searching the document or parsing the source label. */
internal fun LinkAnnotation.Clickable.externalVerdict() = (linkInteractionListener as? ConfirmingLinkListener)?.verdict

/** Retains the existing confirmation route for images, which currently have only a classification. */
internal fun confirmedLinkAnnotation(
    destination: String,
    styles: TextLinkStyles,
    listener: LinkInteractionListener?,
    verdict: MarkdownLinkVerdictFfi.External?,
): LinkAnnotation.Clickable {
    val action = if (listener != null && verdict != null) ConfirmingLinkListener(verdict, listener) else listener
    return LinkAnnotation.Clickable(CONFIRM_LINK_TAG_PREFIX + destination, styles, action)
}

/**
 * Only image alt links lack a verdict. Never fall back to the source URL of a rejected or unsupported link. A link MDK
 * keeps inert stays text, except a relay address, which becomes a copy-only link.
 */
internal fun markdownLabeledLinkAnnotation(
    source: String,
    classification: MarkdownLinkDestinationKindFfi,
    verdict: MarkdownLinkVerdictFfi?,
    visible: List<MarkdownInlineFfi>,
    style: SpanStyle,
    listener: LinkInteractionListener?,
): LinkAnnotation? {
    val styles = TextLinkStyles(style = style)
    if (verdict == MarkdownLinkVerdictFfi.Inert) {
        return markdownRelayAddress(source, classification)?.let { relayLinkAnnotation(it, style, listener) }
    }
    val appLink =
        if (verdict == null) {
            classifiedInAppMarkdownLink(source, classification)
        } else {
            verdict.inAppTarget(classification)
        }
    if (appLink != null) return LinkAnnotation.Clickable(APP_LINK_TAG_PREFIX + appLink, styles, listener)
    val parsed =
        if (verdict == null) {
            classifiedOpenableMarkdownLink(source, classification)
        } else {
            verdict.externalTarget(classification)
        }
    return parsed?.destination?.let { url ->
        val external = verdict as? MarkdownLinkVerdictFfi.External
        val flagged = !external?.confirmationReasons.isNullOrEmpty()
        if (flagged || shouldConfirmMarkdownLink(markdownInlinePlainText(visible), url)) {
            confirmedLinkAnnotation(url, styles, listener, external)
        } else {
            LinkAnnotation.Url(url, styles, listener)
        }
    }
}
