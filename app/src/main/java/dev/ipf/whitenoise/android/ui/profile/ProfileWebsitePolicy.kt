package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.core.MAX_MARKDOWN_DESTINATION_LENGTH
import dev.ipf.whitenoise.android.state.StalenessGuard
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import java.util.Locale

private val PROFILE_WEBSITE_SCHEMES = setOf("http", "https")

/** Invisible code points that are neither controls nor format characters but can hide text inside a URL. */
private val HIDDEN_WEBSITE_CODE_POINTS = setOf(0x034F, 0x115F, 0x1160, 0x17B4, 0x17B5, 0x2800, 0x3164, 0xFFA0)

private val HIDDEN_WEBSITE_CODE_POINT_RANGES =
    listOf(0x180B..0x180F, 0xFE00..0xFE0F, 0xE0000..0xE007F, 0xE0100..0xE01EF)

/**
 * Returns the website a profile published, or null when it cannot be shown and opened safely.
 *
 * Only an explicit absolute `http://` or `https://` URL with a host is accepted; no scheme is guessed. Ordinary
 * spaces around the value are trimmed, but any other whitespace, control, format, bidi or invisible character
 * rejects the whole value instead of being stripped. The shared link parser then checks the authority, rejects
 * credentials and converts the host to ASCII. Path, query and fragment are kept exactly as published, and the
 * result must parse back to itself so the confirmation and the browser open the same destination.
 */
internal fun sanitizeProfileWebsite(raw: String?): ProfileWebsite? {
    if (raw == null || raw.length > MAX_MARKDOWN_DESTINATION_LENGTH) return null
    val value = raw.trim(' ')
    val scheme = value.substringBefore("://", missingDelimiterValue = "").lowercase(Locale.ROOT)
    if (scheme !in PROFILE_WEBSITE_SCHEMES || !value.codePoints().allMatch(::isProfileWebsiteCodePointAllowed)) {
        return null
    }
    val parsed = parsedOpenableMarkdownLink(value) ?: return null
    val authority = parsed.effectiveAuthority ?: return null
    val destination = parsed.destination
    val stable = parsedOpenableMarkdownLink(destination)
    return if (
        destination.length <= MAX_MARKDOWN_DESTINATION_LENGTH &&
        stable?.destination == destination &&
        stable.effectiveAuthority == authority
    ) {
        ProfileWebsite(destination, authority)
    } else {
        null
    }
}

/** True for a code point that is visible and unambiguous inside a website address. */
private fun isProfileWebsiteCodePointAllowed(codePoint: Int): Boolean {
    if (Character.isISOControl(codePoint) || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
        return false
    }
    val hidden =
        codePoint in HIDDEN_WEBSITE_CODE_POINTS || HIDDEN_WEBSITE_CODE_POINT_RANGES.any { codePoint in it }
    return !hidden &&
        when (Character.getType(codePoint).toByte()) {
            Character.FORMAT,
            Character.SURROGATE,
            Character.PRIVATE_USE,
            Character.UNASSIGNED,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            -> false
            else -> true
        }
}

/**
 * Reads a person's cached website once within the profile-cache lifetime current at the start.
 *
 * [readCached] receives the lifetime check and must call it inside its native dispatch, so a read queued before an
 * account switch never reaches storage for the next account. A failed read, a stale lifetime or an unusable value
 * all return null; cancellation propagates.
 */
internal suspend fun readPinnedProfileWebsite(
    lifetime: StalenessGuard,
    readCached: suspend (isCurrent: () -> Boolean) -> String?,
): ProfileWebsite? {
    val epoch = lifetime.capture()
    val isCurrent = { lifetime.isCurrent(epoch) }
    val raw = runCatchingException { readCached(isCurrent) }.getOrNull()
    return if (isCurrent()) sanitizeProfileWebsite(raw) else null
}
