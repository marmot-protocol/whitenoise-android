package dev.ipf.whitenoise.android.core

import java.net.URI
import java.util.Locale

/** A bounded direct GIPHY media link, optionally carrying the iOS picker's attribution. */
@Suppress("ReturnCount") // Trust-boundary parsing fails closed at each rejected envelope or URL property.
data class RemoteGiphyMedia(
    val url: String,
    val attribution: String?,
) {
    /** MIME hint and fetch URL; legacy MP4 renditions map to the same CDN GIF rendition used by iOS playback. */
    fun imageRequest(): ImageRequest? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val extension = uri.path?.substringAfterLast('.', missingDelimiterValue = "")?.lowercase(Locale.ROOT)
        val requestUrl =
            if (extension == "mp4") {
                val gifPath = uri.rawPath.dropLast(3) + "gif"
                URI(uri.scheme, uri.rawAuthority, gifPath, uri.rawQuery, uri.rawFragment).toASCIIString()
            } else {
                url
            }
        if (!isAllowedMediaUrl(requestUrl)) return null
        return ImageRequest(
            url = requestUrl,
            mediaType = if (extension == "webp") "image/webp" else "image/gif",
        )
    }

    /** Bounded decoder inputs derived entirely from the validated envelope URL. */
    data class ImageRequest(
        val url: String,
        val mediaType: String,
    )

    /** Encodes the same attributed message that the iOS composer sends. */
    fun wireText(): String =
        buildString {
            append(url)
            append('\n')
            append(ATTRIBUTION_PREFIX)
            attribution?.let { append(CREATOR_SEPARATOR).append(it) }
        }

    companion object {
        const val MAX_WIRE_TEXT_LENGTH = 2304
        const val MAX_MEDIA_URL_LENGTH = 2048
        const val MAX_ATTRIBUTION_LENGTH = 80
        private const val ATTRIBUTION_PREFIX = "via GIPHY"
        private const val CREATOR_SEPARATOR = " · "
        private const val HTTPS_PORT = 443
        private const val HTTPS_PREFIX = "https:"
        private val numberedMediaHost = Regex("media\\d+\\.giphy\\.com", RegexOption.IGNORE_CASE)
        private val allowedExtensions = setOf("gif", "webp", "mp4")

        /** Accepts standalone media links and iOS envelopes, including surrounding whitespace and CRLF. */
        fun parse(raw: String): RemoteGiphyMedia? {
            if (raw.length > MAX_WIRE_TEXT_LENGTH) return null
            val text = raw.trim()
            val newline = text.indexOf('\n')
            val url = if (newline < 0) text else text.substring(0, newline).trim()
            if (!isAllowedMediaUrl(url)) {
                return null
            }
            if (newline < 0) {
                return RemoteGiphyMedia(url = url, attribution = null)
            }
            if (text.indexOf('\n', newline + 1) != -1) return null
            val attributionLine = text.substring(newline + 1)
            val attribution =
                when {
                    attributionLine == ATTRIBUTION_PREFIX -> null
                    attributionLine.startsWith(ATTRIBUTION_PREFIX + CREATOR_SEPARATOR) ->
                        attributionLine.removePrefix(ATTRIBUTION_PREFIX + CREATOR_SEPARATOR)
                    else -> return null
                }
            if (attribution != null && !isExactAttribution(attribution)) return null
            return RemoteGiphyMedia(url = url, attribution = attribution)
        }

        /** Detects the bounded GIPHY envelope shape for compact previews without leaking its CDN URL. */
        fun isEnvelopeText(raw: String?): Boolean {
            if (raw == null || raw.length > MAX_WIRE_TEXT_LENGTH) return false
            val text = raw.trim()
            val newline = text.indexOf('\n')
            if (newline < 0) {
                return isAllowedMediaUrl(text)
            }
            val tail = text.substring(newline + 1)
            val attributionShaped = tail.startsWith(ATTRIBUTION_PREFIX) || ATTRIBUTION_PREFIX.startsWith(tail)
            return attributionShaped && isAllowedGiphyAuthority(text.substring(0, newline).trim())
        }

        /** Restricts media loads, including redirects, to approved GIPHY CDN URLs and formats. */
        fun isAllowedMediaUrl(raw: String): Boolean {
            if (!hasHttpsPrefix(raw)) return false
            if (raw.length > MAX_MEDIA_URL_LENGTH || raw.any { it == '\r' || it == '\n' }) return false
            val uri = runCatching { URI(raw) }.getOrNull() ?: return false
            if (!hasAllowedAuthority(uri)) return false
            val extension = uri.path?.substringAfterLast('.', missingDelimiterValue = "")?.lowercase(Locale.ROOT)
            return extension in allowedExtensions
        }

        /** URL-only host predicate used at every redirect hop by [SafeHttpsGet]. */
        fun isAllowedMediaHost(host: String?): Boolean {
            val normalized = host?.lowercase(Locale.ROOT) ?: return false
            return normalized == "media.giphy.com" ||
                normalized == "i.giphy.com" ||
                numberedMediaHost.matches(normalized)
        }

        /** Whether [raw] is an HTTPS link of normal length to a GIF host, without credentials or another port. */
        private fun isAllowedGiphyAuthority(raw: String): Boolean {
            if (!hasHttpsPrefix(raw) || raw.length > MAX_MEDIA_URL_LENGTH) return false
            val uri = runCatching { URI(raw) }.getOrNull() ?: return false
            return hasAllowedAuthority(uri)
        }

        /**
         * Whether [raw] can be an HTTPS URL at all. Every chat row and bubble asks this of its message text, and
         * parsing ordinary text as a URI throws, so only text with this prefix is worth parsing.
         */
        private fun hasHttpsPrefix(raw: String): Boolean = raw.startsWith(HTTPS_PREFIX, ignoreCase = true)

        private fun hasAllowedAuthority(uri: URI): Boolean =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host != null &&
                uri.rawUserInfo.isNullOrEmpty() &&
                (uri.port == -1 || uri.port == HTTPS_PORT) &&
                isAllowedMediaHost(uri.host)

        private fun isExactAttribution(raw: String): Boolean =
            raw.codePointCount(0, raw.length) <= MAX_ATTRIBUTION_LENGTH &&
                ProfileSanitizer.displayName(raw) == raw
    }
}
