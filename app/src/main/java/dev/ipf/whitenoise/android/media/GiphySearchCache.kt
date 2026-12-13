package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import java.util.Locale

private enum class GiphyCacheMode { Search, Trending }

private data class GiphyCacheKey(
    val mode: GiphyCacheMode,
    val language: String,
    val query: String,
    val offset: Int,
)

/** Normalizes [query], [language], and [offset] into a search key, or returns null for invalid inputs. */
private fun giphySearchCacheKey(
    query: String,
    language: String,
    offset: Int,
): GiphyCacheKey? {
    val normalizedQuery = query.trim().lowercase(Locale.ROOT)
    return if (offset < 0 || normalizedQuery.isEmpty()) {
        null
    } else {
        val normalizedLang = language.trim().lowercase(Locale.ROOT).ifBlank { "en" }
        GiphyCacheKey(GiphyCacheMode.Search, normalizedLang, normalizedQuery, offset)
    }
}

/** Builds a trending cache key for [offset], or returns null when [offset] is negative. */
private fun giphyTrendingCacheKey(offset: Int): GiphyCacheKey? =
    when {
        offset < 0 -> null
        else -> GiphyCacheKey(GiphyCacheMode.Trending, "", "", offset)
    }

/**
 * Bounded in-memory LRU + TTL cache for GIPHY search and trending pages keyed by
 * `(mode, language, normalized query, offset)`. Reopening the picker or revisiting a recent page
 * avoids repeating the JSON request.
 */
internal class GiphySearchCache(
    ttlMillis: Long = DEFAULT_TTL_MILLIS,
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private val store = BoundedTtlLruCache<GiphyCacheKey, GiphySearchPage>(ttlMillis, maxEntries, nowMillis)

    /** Captures the current clear generation so in-flight requests cannot repopulate after [clear]. */
    fun currentGeneration(): Long = store.currentGeneration()

    /** Returns an unexpired cached search page for ([query], [language], [offset]), or null on miss. */
    fun getSearchPage(
        query: String,
        language: String,
        offset: Int = 0,
    ): GiphySearchPage? = giphySearchCacheKey(query, language, offset)?.let(store::get)

    /** Stores a cached search [page] if [expectedGeneration] still matches, trimming LRU entries. */
    fun putSearchPage(
        query: String,
        language: String,
        offset: Int = 0,
        page: GiphySearchPage,
        expectedGeneration: Long? = null,
    ) {
        giphySearchCacheKey(query, language, offset)?.let { store.put(it, page, expectedGeneration) }
    }

    /** Returns an unexpired cached trending page for [offset], or null on miss. */
    fun getTrendingPage(offset: Int = 0): GiphySearchPage? = giphyTrendingCacheKey(offset)?.let(store::get)

    /** Stores a cached trending [page] for [offset] if [expectedGeneration] still matches. */
    fun putTrendingPage(
        offset: Int = 0,
        page: GiphySearchPage,
        expectedGeneration: Long? = null,
    ) {
        giphyTrendingCacheKey(offset)?.let { store.put(it, page, expectedGeneration) }
    }

    /** Evicts all cached search and trending responses and advances the generation fence. */
    fun clear() = store.clear()

    companion object {
        val shared = GiphySearchCache()
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
