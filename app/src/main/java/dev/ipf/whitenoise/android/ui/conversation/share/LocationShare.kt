package dev.ipf.whitenoise.android.ui.conversation.share

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import android.os.CancellationSignal
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * One-shot location payload for the outgoing share flow — never stored
 * anywhere else, never part of a tracking session. Isolated from the send
 * path so a structured location bubble can replace the text fallback later.
 */
internal data class SharedLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Int?,
)

/** Always dot-decimal — a locale comma separator would break the URL. */
internal fun formatCoordinate(value: Double): String = String.format(Locale.US, "%.6f", value)

/**
 * Text fallback until a structured location message kind exists. The
 * `maps?q=lat,lng` form is the precise point query every maps app resolves,
 * so a peer on any client at least gets a tappable, accurate link — and our
 * own clients can parse the coordinates back out with
 * [parseSharedLocationFromText] to draw a map bubble.
 */
internal fun formatLocationShareText(location: SharedLocation): String =
    "Location: https://maps.google.com/maps?q=${formatCoordinate(location.latitude)},${formatCoordinate(location.longitude)}"

private const val HTTPS_SCHEME = "https://"
private const val LOCATION_PREFIX = "location:"
private const val URL_OPENING_DELIMITERS = "([<\"'"
private const val URL_TRAILING_PUNCTUATION = ".,;:!?'\">]"

/**
 * Recovers coordinates from a shared-location message so the bubble can draw a
 * map. Supports Android's own share text alongside explicit-coordinate HTTPS
 * links from Google Maps, Apple Maps, OpenStreetMap, and Kagi Maps without
 * making network requests. The link may sit anywhere in the body
 * ("Meet me here: <link>"); [isBareLocationShare] decides whether that prose
 * also renders. The first link with in-range coordinates wins, so a bad link
 * cannot hide a later one.
 */
internal fun parseSharedLocationFromText(text: String): SharedLocation? {
    var cursor = 0
    var found: SharedLocation? = null
    while (cursor < text.length && found == null) {
        val start = text.indexOf(HTTPS_SCHEME, startIndex = cursor, ignoreCase = true)
        if (start < 0) {
            cursor = text.length
        } else {
            var wordStart = start
            while (wordStart > 0 && !text[wordStart - 1].isWhitespace()) {
                wordStart -= 1
            }
            var wordEnd = start + HTTPS_SCHEME.length
            while (wordEnd < text.length && !text[wordEnd].isWhitespace()) {
                wordEnd += 1
            }
            val prefix = text.substring(wordStart, start)
            if (isValidUrlPrefix(prefix)) {
                val candidate = trimTrailingUrlPunctuation(text.substring(start, wordEnd))
                found = parseLocationUrl(candidate)
            }
            cursor = wordEnd
        }
    }
    return found
}

private fun isValidUrlPrefix(prefix: String): Boolean {
    val core = prefix.trimStart { it in "(\"<'" }
    val hasMarkdownWrapper = core.startsWith('[') && core.endsWith("](")
    val hasSafeLabel = !core.contains("//") && core.none { it in "?=:" }
    val isMarkdownPrefix = hasMarkdownWrapper && hasSafeLabel
    return prefix.all { it in URL_OPENING_DELIMITERS } ||
        prefix.equals(LOCATION_PREFIX, ignoreCase = true) ||
        isMarkdownPrefix
}

private fun trimTrailingUrlPunctuation(token: String): String {
    var end = token.length
    val openParens = token.count { it == '(' }
    var closeParens = token.count { it == ')' }
    while (end > 0) {
        val last = token[end - 1]
        if (last in URL_TRAILING_PUNCTUATION) {
            end -= 1
        } else if (last == ')' && closeParens > openParens) {
            closeParens -= 1
            end -= 1
        } else {
            break
        }
    }
    return token.substring(0, end)
}

/** True when the body is only a single supported maps link, so the map card replaces the text. */
internal fun isBareLocationShare(text: String): Boolean {
    val trimmed = text.trim()
    val afterPrefix =
        if (trimmed.startsWith(LOCATION_PREFIX, ignoreCase = true)) {
            trimmed.substring(LOCATION_PREFIX.length).trimStart()
        } else {
            trimmed
        }
    return afterPrefix.isNotEmpty() &&
        afterPrefix.none { it.isWhitespace() } &&
        parseLocationUrl(afterPrefix) != null
}

internal fun locationGrantAllowsSharing(grants: Map<String, Boolean>): Boolean =
    grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
        grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true

/**
 * GPS needs the fine grant; fused/network/passive work with approximate-only,
 * so a user who chose "approximate location" still gets a fix.
 */
internal fun selectLocationProvider(
    enabledProviders: List<String>,
    hasFineGrant: Boolean,
): String? {
    val preferred =
        if (hasFineGrant) {
            listOf(
                LocationManager.FUSED_PROVIDER,
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER,
            )
        } else {
            listOf(
                LocationManager.FUSED_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER,
            )
        }
    return preferred.firstOrNull { it in enabledProviders }
}

/** Single current-location request; the caller has already secured a grant. */
@SuppressLint("MissingPermission")
internal suspend fun fetchCurrentLocation(
    context: Context,
    hasFineGrant: Boolean,
): SharedLocation? {
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val provider = selectLocationProvider(manager.getProviders(true), hasFineGrant) ?: return null
    return suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        runCatching {
            manager.getCurrentLocation(provider, signal, context.mainExecutor) { location ->
                continuation.resume(
                    location?.let {
                        SharedLocation(
                            latitude = it.latitude,
                            longitude = it.longitude,
                            accuracyMeters = if (it.hasAccuracy()) it.accuracy.roundToInt() else null,
                        )
                    },
                )
            }
        }.onFailure { continuation.resume(null) }
    }
}
