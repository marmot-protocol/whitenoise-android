// Link destination policy: scheme allowlist, authority checks and MDK classification, one owner for every opener.
@file:Suppress("TooManyFunctions", "MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.ChatLinkParse
import dev.ipf.whitenoise.android.core.ProfileLink
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * Schemes handed to `ACTION_VIEW`; everything else stays inert text. `tel:` and
 * custom app schemes are excluded so an untrusted peer link can't dial or
 * deep-link into another app; `nostr:` routes in-app via
 * [NOSTR_PROFILE_LINK_TAG_PREFIX], never out.
 */
internal data class ParsedOpenableMarkdownLink(
    val destination: String,
    val effectiveAuthority: String?,
)

/**
 * Openable destination for an MDK autolink, normalized at the boundary so the gate,
 * the annotation and the eventual ACTION_VIEW all see the same trimmed value.
 * A bare email opens through `mailto:` and a bare `www.` host through `https://`,
 * while the visible text stays exactly what the sender typed.
 */
internal fun markdownAutolinkDestination(
    url: String,
    kind: MarkdownAutolinkKindFfi,
): String {
    val trimmed = url.trim()
    return when {
        kind == MarkdownAutolinkKindFfi.EMAIL && !trimmed.startsWith("mailto:", ignoreCase = true) -> "mailto:$trimmed"
        kind == MarkdownAutolinkKindFfi.WWW && trimmed.startsWith("www.", ignoreCase = true) -> "https://$trimmed"
        else -> trimmed
    }
}

/**
 * The canonical form of a chat or profile link the app opens itself (#3658), or null for any other
 * destination. A chat link with an unusable id stays inert rather than tappable.
 */
internal fun inAppMarkdownLink(dest: String): String? {
    val trimmed = dest.trim()
    if (trimmed.substringBefore(':', "").lowercase(Locale.ROOT) !in ProfileLink.PROFILE_SCHEMES) return null
    return when (val chat = ChatLink.parse(trimmed)) {
        is ChatLinkParse.Valid -> ChatLink.uri(chat.groupIdHex)
        ChatLinkParse.Malformed -> null
        ChatLinkParse.NotChatLink -> ProfileLink.parse(trimmed)?.uri
    }
}

/**
 * Enforces [MarkdownLinkDestinationKindFfi] alongside Android’s scheme allowlist so a destination becomes
 * actionable only when both agree. External opens need the exact family (`Web` for http(s), `Contact` for
 * mailto). The app's own chat and profile links accept `App`, or `Unknown` for a flavor scheme MDK does not
 * know (such as `whitenoise-dev`); for `Link` and `Autolink` nodes MDK's `Inert` verdict still governs those
 * before this check runs, while `MarkdownInlineFfi.Image` does not carry a verdict yet. `Dangerous`,
 * `Sensitive`, `Relative`, and `Nostr` destinations stay inert here (`Nostr` `InApp` profile verdicts are
 * routed separately in `MarkdownLinkVerdict.kt`).
 */
internal fun markdownDestinationClassificationAllows(
    classification: MarkdownLinkDestinationKindFfi,
    destination: String,
): Boolean =
    when (destination.trim().substringBefore(':', "").lowercase(Locale.ROOT)) {
        "http", "https" -> classification == MarkdownLinkDestinationKindFfi.WEB
        "mailto" -> classification == MarkdownLinkDestinationKindFfi.CONTACT
        in ProfileLink.PROFILE_SCHEMES ->
            classification == MarkdownLinkDestinationKindFfi.APP ||
                classification == MarkdownLinkDestinationKindFfi.UNKNOWN
        else -> false
    }

/** [parsedOpenableMarkdownLink] for an MDK destination, refused unless its classification agrees. */
internal fun classifiedOpenableMarkdownLink(
    dest: String,
    classification: MarkdownLinkDestinationKindFfi,
): ParsedOpenableMarkdownLink? {
    val parsed = parsedOpenableMarkdownLink(dest)
    return parsed?.takeIf { markdownDestinationClassificationAllows(classification, it.destination) }
}

/** [inAppMarkdownLink] for an MDK destination, refused unless its classification agrees. */
internal fun classifiedInAppMarkdownLink(
    dest: String,
    classification: MarkdownLinkDestinationKindFfi,
): String? = inAppMarkdownLink(dest)?.takeIf { markdownDestinationClassificationAllows(classification, dest) }

/** Parses an allowed link and canonicalizes Unicode HTTP hosts to their ASCII form. */
internal fun parsedOpenableMarkdownLink(dest: String): ParsedOpenableMarkdownLink? {
    val trimmed = dest.trim()
    if (trimmed.isEmpty() || ProfileSanitizer.stripUnsafe(trimmed) != trimmed) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    return when (uri.scheme?.lowercase(Locale.ROOT)) {
        "http", "https" -> parsedHttpMarkdownLink(uri)
        "mailto" ->
            uri.rawSchemeSpecificPart
                ?.takeIf { it.isNotBlank() }
                ?.let { ParsedOpenableMarkdownLink(trimmed, null) }
        else -> null
    }
}

internal fun isOpenableMarkdownLink(dest: String): Boolean = parsedOpenableMarkdownLink(dest) != null

/**
 * A `ws://` or `wss://` relay address that MDK's parser labels `Web`, checked and canonicalized like an http link, or
 * null for anything else. MDK's verdict keeps such a link from opening, so the app only ever copies it: it never
 * opens it, fetches a preview of it or connects to it.
 */
internal fun markdownRelayAddress(
    dest: String,
    classification: MarkdownLinkDestinationKindFfi,
): String? {
    if (classification != MarkdownLinkDestinationKindFfi.WEB) return null
    val trimmed = dest.trim()
    if (trimmed.isEmpty() || ProfileSanitizer.stripUnsafe(trimmed) != trimmed) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in RELAY_LINK_SCHEMES) return null
    return parsedHttpMarkdownLink(uri)?.destination
}

/** The WebSocket schemes relays use, which a message can name but never open. */
private val RELAY_LINK_SCHEMES = setOf("ws", "wss")

/** Security-relevant authority shown separately from the truncated full URL. */
internal fun markdownLinkEffectiveAuthority(dest: String) = parsedOpenableMarkdownLink(dest)?.effectiveAuthority

private fun parsedHttpMarkdownLink(uri: URI): ParsedOpenableMarkdownLink? {
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    val rawAuthority = uri.rawAuthority ?: return null
    if (rawAuthority.isBlank() || uri.rawUserInfo != null || '@' in rawAuthority) return null
    val canonicalAuthority = canonicalHttpAuthority(rawAuthority, uri) ?: return null
    val rawSchemeSpecificPart = uri.rawSchemeSpecificPart ?: return null
    val authorityPrefix = "//$rawAuthority"
    if (!rawSchemeSpecificPart.startsWith(authorityPrefix)) return null
    val suffix = rawSchemeSpecificPart.removePrefix(authorityPrefix)
    val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
    val destination = "$scheme://$canonicalAuthority$suffix$fragment"
    val canonicalUri = runCatching { URI(destination) }.getOrNull() ?: return null
    if (canonicalUri.rawUserInfo != null || canonicalUri.host.isNullOrBlank()) return null
    return ParsedOpenableMarkdownLink(
        destination = destination,
        effectiveAuthority = "$scheme://$canonicalAuthority",
    )
}

private fun canonicalHttpAuthority(
    rawAuthority: String,
    uri: URI,
): String? {
    if (rawAuthority.startsWith('[')) {
        val closingBracket = rawAuthority.indexOf(']')
        if (closingBracket <= 1 || uri.host.isNullOrBlank()) return null
        val host = rawAuthority.substring(0, closingBracket + 1).lowercase(Locale.ROOT)
        val port = canonicalPortSuffix(rawAuthority.substring(closingBracket + 1)) ?: return null
        return host + port
    }
    if (rawAuthority.count { it == ':' } > 1) return null
    val portSeparator = rawAuthority.lastIndexOf(':')
    val rawHost = if (portSeparator >= 0) rawAuthority.substring(0, portSeparator) else rawAuthority
    val rawPort = if (portSeparator >= 0) rawAuthority.substring(portSeparator) else ""
    val host =
        runCatching { IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES) }
            .getOrNull()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotBlank() }
            ?: return null
    val port = canonicalPortSuffix(rawPort) ?: return null
    return host + port
}

private fun canonicalPortSuffix(rawPort: String): String? {
    if (rawPort.isEmpty()) return ""
    if (!rawPort.startsWith(':')) return null
    val port = rawPort.drop(1).toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
    return ":$port"
}

/**
 * Same fire-and-catch pattern as `openAttachmentExternally`: no
 * `resolveActivity` pre-flight (package visibility makes it lie), just catch
 * `ActivityNotFoundException` as the authoritative "no handler" signal and
 * swallow it — a dead tap beats a crash. One ACTION_VIEW path serves every
 * allowed external scheme.
 */
internal fun openMarkdownLink(
    context: android.content.Context,
    url: String,
    onWebLinkActivated: ((String) -> Boolean)? = null,
) {
    // Re-parse at launch so ACTION_VIEW receives the same canonical target the
    // annotation and confirmation UI were built from.
    val parsedLink = parsedOpenableMarkdownLink(url) ?: return
    if (onWebLinkActivated?.invoke(parsedLink.destination) == true) return
    val intent =
        android.content
            .Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(parsedLink.destination))
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
    try {
        context.startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        // No handler for this scheme on the device — nothing sane to do.
    }
}
