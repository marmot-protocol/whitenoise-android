package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.SafeHttpsGet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.resume

private const val GIPHY_API_HOST = "api.giphy.com"
private const val GIPHY_MESSAGING_BUNDLE = "messaging_non_clips"
internal const val GIPHY_PAGE_SIZE = 24
internal const val GIPHY_MAX_PAGES = 3
internal const val GIPHY_MAX_TOTAL_RESULTS = GIPHY_PAGE_SIZE * GIPHY_MAX_PAGES
private const val MAX_RESPONSE_BYTES = 1024 * 1024
private const val GIPHY_PREFERRED_MEDIA_BYTES = 2 * 1024 * 1024
internal const val GIPHY_MAX_MEDIA_BYTES = 5 * 1024 * 1024
internal const val GIPHY_QUERY_MAX_LENGTH = 50
internal const val GIPHY_USER_AGENT = "WhiteNoise/Android"
private const val GIPHY_DOWNSAMPLED_FRAMES = 6

/** The title, bounded send rendition, and compact preview rendition used for picker tiles. */
internal data class GiphySearchResult(
    val title: String?,
    val media: RemoteGiphyMedia,
    val previewMedia: RemoteGiphyMedia = media,
)

/** One decoded page of GIPHY results along with bounded pagination state. */
internal data class GiphySearchPage(
    val results: List<GiphySearchResult>,
    val nextOffset: Int?,
    val hasMore: Boolean,
)

/** Direct, user-initiated GIPHY search and trending client. Keys and queries never follow redirects. */
internal class GiphySearchClient(
    private val apiKey: String,
    private val cache: GiphySearchCache = GiphySearchCache.shared,
) {
    /** Returns null for a failed request or malformed response, and an empty list for no usable results. */
    suspend fun search(
        query: String,
        language: String,
    ): List<GiphySearchResult>? = searchPage(query, language, offset = 0)?.results

    /** Fetches one bounded page of search results, reusing the TTL cache when available. */
    suspend fun searchPage(
        query: String,
        language: String,
        offset: Int = 0,
    ): GiphySearchPage? {
        val cacheGeneration = cache.currentGeneration()
        return withContext(Dispatchers.IO) {
            val url =
                giphySearchUrl(query, apiKey, language, offset)
                    ?: return@withContext GiphySearchPage(emptyList(), nextOffset = null, hasMore = false)
            cache.getSearchPage(query, language, offset)?.let { return@withContext it }
            fetchPage(url, offset)?.also { page ->
                cache.putSearchPage(query, language, offset, page, expectedGeneration = cacheGeneration)
            }
        }
    }

    /** Fetches one bounded page of trending GIFs after explicit user action, reusing the TTL cache. */
    suspend fun trendingPage(offset: Int = 0): GiphySearchPage? {
        val cacheGeneration = cache.currentGeneration()
        return withContext(Dispatchers.IO) {
            val url =
                giphyTrendingUrl(apiKey, offset)
                    ?: return@withContext GiphySearchPage(emptyList(), nextOffset = null, hasMore = false)
            cache.getTrendingPage(offset)?.let { return@withContext it }
            fetchPage(url, offset)?.also { page ->
                cache.putTrendingPage(offset, page, expectedGeneration = cacheGeneration)
            }
        }
    }

    private suspend fun fetchPage(
        url: String,
        requestedOffset: Int,
    ): GiphySearchPage? {
        val bytes =
            suspendCancellableCoroutine { continuation ->
                val response =
                    SafeHttpsGet.get(
                        url = url,
                        maxBodyBytes = MAX_RESPONSE_BYTES,
                        connectTimeoutMillis = 5_000,
                        readTimeoutMillis = 8_000,
                        requestHeaders = mapOf("Accept" to "application/json", "User-Agent" to GIPHY_USER_AGENT),
                        maxRedirectHops = 0,
                        hostAllowed = { it.host.equals(GIPHY_API_HOST, ignoreCase = true) },
                        contentTypeAllowed = { it?.substringBefore(';')?.trim().equals("application/json", true) },
                        registerCancellation = { cancel ->
                            continuation.invokeOnCancellation { cancel() }
                        },
                    )
                continuation.resume(response)
            }
        return bytes?.let { decodeGiphySearchPage(it.decodeToString(), requestedOffset) }
    }
}

/** Builds a URL containing only GIPHY's search inputs, with no account identifiers. */
internal fun giphySearchUrl(
    query: String,
    apiKey: String,
    language: String,
    offset: Int = 0,
): String? {
    val trimmed = query.trim()
    val length = trimmed.codePointCount(0, trimmed.length)
    if (apiKey.isBlank() || length !in 1..GIPHY_QUERY_MAX_LENGTH || offset !in 0 until GIPHY_MAX_TOTAL_RESULTS) {
        return null
    }
    val parameters =
        linkedMapOf(
            "api_key" to apiKey,
            "q" to trimmed,
            "limit" to GIPHY_PAGE_SIZE.toString(),
            "offset" to offset.toString(),
            "rating" to "pg-13",
            "lang" to language.ifBlank { "en" },
            "bundle" to GIPHY_MESSAGING_BUNDLE,
        )
    return buildGiphyApiUrl("/v1/gifs/search", parameters)
}

/** Builds a URL containing only GIPHY's trending parameters, with no account identifiers. */
internal fun giphyTrendingUrl(
    apiKey: String,
    offset: Int = 0,
): String? {
    if (apiKey.isBlank() || offset !in 0 until GIPHY_MAX_TOTAL_RESULTS) return null
    val parameters =
        linkedMapOf(
            "api_key" to apiKey,
            "limit" to GIPHY_PAGE_SIZE.toString(),
            "offset" to offset.toString(),
            "rating" to "pg-13",
            "bundle" to GIPHY_MESSAGING_BUNDLE,
        )
    return buildGiphyApiUrl("/v1/gifs/trending", parameters)
}

private fun buildGiphyApiUrl(
    path: String,
    parameters: Map<String, String>,
): String {
    val encoded = parameters.entries.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
    return "https://$GIPHY_API_HOST$path?$encoded"
}

/** Selects compatible GIF renditions while retaining the provider's ordering and safe creator attribution. */
internal fun decodeGiphySearchResults(body: String): List<GiphySearchResult>? = decodeGiphySearchPage(body)?.results

/** Decodes one page of GIPHY results and computes whether another bounded page can be fetched. */
internal fun decodeGiphySearchPage(
    body: String,
    requestedOffset: Int = 0,
): GiphySearchPage? {
    val (root, data) =
        try {
            val parsed = JSONObject(body)
            parsed to parsed.getJSONArray("data")
        } catch (_: JSONException) {
            return null
        }
    val items =
        (0 until minOf(data.length(), GIPHY_PAGE_SIZE))
            .mapNotNull { data.optJSONObject(it)?.let(::giphyResult) }
            .distinctBy { it.media.url }
    val pagination = root.optJSONObject("pagination")
    val safeOffset = requestedOffset.coerceAtLeast(0)
    val pageOffset = pagination?.optInt("offset", safeOffset)?.coerceAtLeast(safeOffset) ?: safeOffset
    val rawCount = (pagination?.optInt("count", data.length()) ?: data.length()).coerceIn(0, GIPHY_PAGE_SIZE)
    val nextOffsetCandidate = pageOffset.toLong() + rawCount.toLong()
    val totalCount = pagination?.optInt("total_count", -1) ?: -1
    val hasMore =
        rawCount > 0 &&
            nextOffsetCandidate > safeOffset.toLong() &&
            nextOffsetCandidate < GIPHY_MAX_TOTAL_RESULTS.toLong() &&
            if (totalCount >= 0) nextOffsetCandidate < totalCount.toLong() else rawCount >= GIPHY_PAGE_SIZE
    return GiphySearchPage(
        results = items,
        nextOffset = if (hasMore) nextOffsetCandidate.toInt() else null,
        hasMore = hasMore,
    )
}

/** Selects a bounded rendition and retains only creator attribution that round-trips through chat parsing. */
private fun giphyResult(item: JSONObject): GiphySearchResult? {
    val images = item.optJSONObject("images")
    val url = images?.let(::selectGiphyRendition) ?: return null
    val previewUrl = selectGiphyPreviewRendition(images) ?: url
    val user = item.optJSONObject("user")
    val attribution =
        sequenceOf(
            user?.opt("display_name") as? String,
            user?.opt("username") as? String,
            item.opt("username") as? String,
        ).mapNotNull { ProfileSanitizer.displayName(it)?.trimEnd() }
            .firstOrNull { creator ->
                val media = RemoteGiphyMedia(url, creator)
                RemoteGiphyMedia.parse(media.wireText()) == media
            }
    val sendMedia = RemoteGiphyMedia(url, attribution)
    val previewMedia = if (previewUrl == url) sendMedia else RemoteGiphyMedia(previewUrl, attribution)
    return GiphySearchResult(
        title = ProfileSanitizer.displayName(item.opt("title") as? String),
        media = sendMedia,
        previewMedia = previewMedia,
    )
}

private data class GiphyRendition(
    val url: String,
    val pixels: Long,
    val bytes: Int,
)

/** Prefers the largest full GIF within the 2 MiB budget and falls back to downsampled or smallest valid GIFs. */
private fun selectGiphyRendition(images: JSONObject): String? {
    val originalFrames = images.optJSONObject("original")?.optString("frames")?.toIntOrNull()
    val fullCandidates =
        listOf("original", "downsized_medium", "downsized", "fixed_height", "fixed_width", "fixed_width_small")
            .mapNotNull { images.optJSONObject(it) }
            .mapNotNull { boundedGiphyRendition(it, originalFrames) }
    val downsampledCandidates =
        listOf("fixed_height_downsampled", "fixed_width_downsampled")
            .mapNotNull { images.optJSONObject(it) }
            .mapNotNull { boundedGiphyRendition(it, GIPHY_DOWNSAMPLED_FRAMES) }
    return fullCandidates.filter { it.bytes <= GIPHY_PREFERRED_MEDIA_BYTES }.maxByOrNull { it.pixels }?.url
        ?: downsampledCandidates.filter { it.bytes <= GIPHY_PREFERRED_MEDIA_BYTES }.maxByOrNull { it.pixels }?.url
        ?: (fullCandidates + downsampledCandidates).minByOrNull { it.bytes }?.url
}

/**
 * Selects the smallest compact animated rendition (preferring WebP when provided) suitable for
 * 132dp picker preview tiles, avoiding multi-megabyte downloads while browsing search results.
 */
private fun selectGiphyPreviewRendition(images: JSONObject): String? {
    val originalFrames = images.optJSONObject("original")?.optString("frames")?.toIntOrNull()
    val previewKeys =
        listOf(
            "fixed_width_small",
            "fixed_height_small",
            "fixed_width_downsampled",
            "fixed_height_downsampled",
            "fixed_width",
            "fixed_height",
            "downsized",
        )
    val candidates =
        previewKeys.flatMap { key ->
            images.optJSONObject(key)?.let { rendition ->
                val fallbackFrames = if (key.endsWith("_downsampled")) GIPHY_DOWNSAMPLED_FRAMES else originalFrames
                boundedPreviewRenditions(rendition, fallbackFrames)
            } ?: emptyList()
        }
    return candidates.minByOrNull { it.bytes }?.url
}

/** Extracts bounded WebP and GIF preview candidates from one GIPHY [rendition] entry. */
private fun boundedPreviewRenditions(
    rendition: JSONObject,
    originalFrames: Int?,
): List<GiphyRendition> {
    val result = mutableListOf<GiphyRendition>()
    boundedGiphyRendition(
        rendition = rendition,
        originalFrames = originalFrames,
        urlField = "webp",
        sizeField = "webp_size",
        allowWebp = true,
    )?.let(result::add)
    boundedGiphyRendition(rendition, originalFrames)?.let(result::add)
    return result
}

/** Checks provider metadata against the same size and animation budgets as the local decoder. */
private fun boundedGiphyRendition(
    rendition: JSONObject,
    originalFrames: Int?,
    urlField: String = "url",
    sizeField: String = "size",
    allowWebp: Boolean = false,
): GiphyRendition? {
    val url = canonicalGiphyRenditionUrl(rendition.optString(urlField, ""), allowWebp) ?: return null
    val path = URI(url).path.orEmpty().lowercase(Locale.ROOT)
    val width = rendition.optInt("width")
    val height = rendition.optInt("height")
    val frames = rendition.optInt("frames", originalFrames ?: 1)
    val pixels = width.toLong() * height
    val fitsCanvas =
        width in 1..MAX_ANIMATION_SOURCE_EDGE_PX &&
            height in 1..MAX_ANIMATION_SOURCE_EDGE_PX &&
            pixels <= MAX_ANIMATION_SOURCE_CANVAS_PIXELS
    val fitsWork = frames in 1..MAX_ANIMATION_SOURCE_FRAMES && pixels * frames <= MAX_ANIMATION_SOURCE_WORK_PIXELS
    val size = rendition.optInt(sizeField)
    val validExtension = path.endsWith(".gif") || (allowWebp && path.endsWith(".webp"))
    val fitsMedia = validExtension && size in 1..GIPHY_MAX_MEDIA_BYTES
    return if (fitsMedia && fitsCanvas && fitsWork) GiphyRendition(url, pixels, size) else null
}

/** Drops search context from both provider path formats before a URL reaches previews or recipients. */
private fun canonicalGiphyRenditionUrl(
    providerUrl: String,
    allowWebp: Boolean = false,
): String? {
    if (!RemoteGiphyMedia.isAllowedMediaUrl(providerUrl)) return null
    val uri = URI(providerUrl)
    val extPattern = if (allowWebp) "(?:gif|webp)" else "gif"
    val renditionPath =
        Regex("^/media/(?:v1\\.[^/]+/)?([A-Za-z0-9]+)/([A-Za-z0-9_.-]+\\.$extPattern)$", RegexOption.IGNORE_CASE)
            .matchEntire(uri.rawPath.orEmpty())
    return renditionPath?.let {
        val (id, filename) = it.destructured
        "https://${uri.host.lowercase(Locale.ROOT)}/media/$id/$filename"
    }
}
