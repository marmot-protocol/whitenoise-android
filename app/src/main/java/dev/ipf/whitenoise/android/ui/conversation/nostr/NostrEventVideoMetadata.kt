package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.whitenoise.android.core.HostSafety
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import java.net.URI
import java.util.Locale

internal data class NostrEventVideoMetadata(
    val url: String,
    val mimeType: String?,
    val dimensions: String?,
    val duration: String?,
)

/**
 * The first author-ordered playable video variant. NIP-71 weights variants equally. HLS playlists are skipped: the
 * isolated player reads one downloaded file and never expands a playlist, so a later file variant is chosen instead.
 */
internal fun NostrEvent.videoMetadata(): NostrEventVideoMetadata? =
    tags
        .asSequence()
        .filter { it.firstOrNull() == "imeta" }
        .take(MAX_VIDEO_TAGS)
        .map(::imetaProperties)
        .mapNotNull { properties ->
            val mimeType =
                properties["m"]
                    ?.firstOrNull()
                    ?.safeField()
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
            val url = properties["url"]?.firstOrNull()?.let(::safeNostrMediaUrl)
            val playable =
                mimeType.isPlayableVideoMimeType() &&
                    (mimeType != null || kind in VIDEO_EVENT_KINDS) &&
                    url?.let(::isPlaylistUrl) != true
            if (url == null || !playable) {
                null
            } else {
                NostrEventVideoMetadata(
                    url = url,
                    mimeType = mimeType,
                    dimensions = properties["dim"]?.firstOrNull()?.safeField(),
                    duration = properties["duration"]?.firstOrNull()?.safeField(),
                )
            }
        }.firstOrNull()

private fun String?.isPlayableVideoMimeType(): Boolean {
    if (this == null) return true
    return startsWith("video/") && this !in PLAYLIST_VIDEO_MIME_TYPES
}

/** An `.m3u8` path names an HLS playlist, which in-app playback refuses whatever type the author declared. */
internal fun isPlaylistUrl(url: String): Boolean =
    runCatching { URI(url).path }
        .getOrNull()
        .orEmpty()
        .endsWith(".m3u8", ignoreCase = true)

/** Each `name value` field's values in author order. A repeated name appends in place, so a long tag stays linear. */
internal fun imetaProperties(tag: List<String>): Map<String, List<String>> {
    val properties = mutableMapOf<String, MutableList<String>>()
    tag.drop(1).forEach { field ->
        val separator = field.indexOf(' ')
        if (separator <= 0 || separator == field.lastIndex) return@forEach
        val name = field.substring(0, separator).lowercase(Locale.ROOT)
        val value = field.substring(separator + 1).trim()
        if (value.isNotEmpty()) properties.getOrPut(name, ::mutableListOf).add(value)
    }
    return properties
}

/** Initial and redirected playback requests enforce the same public-HTTPS policy at dial time. */
internal fun safeNostrMediaUrl(raw: String?): String? {
    val candidate = raw?.trim().orEmpty()
    val uri = runCatching { URI(candidate) }.getOrNull()
    if (candidate.isEmpty() || uri == null) return null
    val usesSafeEndpoint =
        when {
            !uri.scheme.equals("https", ignoreCase = true) -> false
            uri.host.isNullOrBlank() -> false
            !uri.rawUserInfo.isNullOrEmpty() -> false
            uri.port != -1 && uri.port != HTTPS_PORT -> false
            else -> !HostSafety.isPrivateOrLoopbackHost(uri.host)
        }
    return candidate.takeIf { usesSafeEndpoint }
}

/** Compares validated media URLs without changing the address used for fetching or copying. */
internal fun nostrMediaComparisonUri(url: String): URI {
    val uri = URI(url)
    if (uri.port != HTTPS_PORT) return uri
    val authority = uri.rawAuthority
    val start = uri.scheme.length + 3
    return URI(url.replaceRange(start, start + authority.length, authority.substringBeforeLast(':')))
}

/** Compares raster requests by treating an empty path as the root and ignoring fragments. */
internal fun nostrImageComparisonUri(url: String): URI {
    val uri = nostrMediaComparisonUri(url.substringBefore('#'))
    if (uri.rawPath.isNotEmpty()) return uri
    val root = uri.scheme.length + 3 + uri.rawAuthority.length
    return URI(uri.toString().replaceRange(root, root, "/"))
}

private const val HTTPS_PORT = 443
private val PLAYLIST_VIDEO_MIME_TYPES =
    setOf(
        "application/mpegurl",
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
        "video/mpegurl",
        "video/x-mpegurl",
    )

private val VIDEO_EVENT_KINDS = setOf(21, 22, 34_235, 34_236)

private const val MAX_VIDEO_TAGS = 32
