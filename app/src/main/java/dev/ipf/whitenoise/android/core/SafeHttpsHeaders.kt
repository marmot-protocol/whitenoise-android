package dev.ipf.whitenoise.android.core

import java.net.HttpURLConnection

/** Uniform generic User-Agent preventing Dalvik/hardware fingerprinting and app identification (#5398). */
internal const val DEFAULT_SAFE_HTTPS_USER_AGENT = "Mozilla/5.0"

/**
 * Applies a generic default `User-Agent`, every caller-supplied header (dropping blank `User-Agent` overrides and
 * caller-supplied `Host` entries), and finally the authoritative `Host` header for the pinned virtual host.
 */
internal fun HttpURLConnection.applyPinnedRequestHeaders(
    host: String,
    requestHeaders: Map<String, String>,
) {
    val hasExplicitUserAgent =
        requestHeaders.entries.any { (name, value) ->
            name.equals("User-Agent", ignoreCase = true) && value.isNotBlank()
        }
    if (!hasExplicitUserAgent) {
        setRequestProperty("User-Agent", DEFAULT_SAFE_HTTPS_USER_AGENT)
    }
    requestHeaders.forEach { (name, value) ->
        val isHost = name.equals("Host", ignoreCase = true)
        val isBlankUserAgent = name.equals("User-Agent", ignoreCase = true) && value.isBlank()
        if (!isHost && !isBlankUserAgent) {
            setRequestProperty(name, value)
        }
    }
    // The URL authority is the IP literal, so restore the real virtual
    // host at the HTTP layer. Set last so no caller header can shadow it.
    setRequestProperty("Host", host)
}
