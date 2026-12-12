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

private data class GiphyCacheEntry(
    val page: GiphySearchPage,
    val expiresAtMillis: Long,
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

/** Drops expired entries from [entries] while the caller holds the cache lock. */
private fun pruneExpiredGiphyEntries(
    entries: LinkedHashMap<GiphyCacheKey, GiphyCacheEntry>,
    nowMillis: Long,
) {
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
        if (iterator.next().value.expiresAtMillis <= nowMillis) {
            iterator.remove()
        }
    }
}

/**
 * Bounded in-memory LRU + TTL cache for GIPHY search and trending pages keyed by
 * `(mode, language, normalized query, offset)`. Reopening the picker or revisiting a recent page
 * avoids repeating the JSON request.
 */
internal class GiphySearchCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lock = Any()
    private val entries = LinkedHashMap<GiphyCacheKey, GiphyCacheEntry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var generation = 0L

    /** Captures the current clear generation so in-flight requests cannot repopulate after [clear]. */
    fun currentGeneration(): Long = synchronized(lock) { generation }

    /** Returns unexpired first-page search results for normalized ([query], [language]), or null on miss. */
    fun get(
        query: String,
        language: String,
    ): List<GiphySearchResult>? = getSearchPage(query, language, offset = 0)?.results

    /** Stores first-page search [results] for normalized ([query], [language]) if [expectedGeneration] matches. */
    fun put(
        query: String,
        language: String,
        results: List<GiphySearchResult>,
        expectedGeneration: Long? = null,
    ) {
        putSearchPage(
            query = query,
            language = language,
            offset = 0,
            page = GiphySearchPage(results = results, nextOffset = null, hasMore = false),
            expectedGeneration = expectedGeneration,
        )
    }

    /** Returns an unexpired cached search page for ([query], [language], [offset]), or null on miss. */
    fun getSearchPage(
        query: String,
        language: String,
        offset: Int = 0,
    ): GiphySearchPage? = getKey(giphySearchCacheKey(query, language, offset))

    /** Stores a cached search [page] if [expectedGeneration] still matches, trimming LRU entries. */
    fun putSearchPage(
        query: String,
        language: String,
        offset: Int = 0,
        page: GiphySearchPage,
        expectedGeneration: Long? = null,
    ) {
        putKey(giphySearchCacheKey(query, language, offset), page, expectedGeneration)
    }

    /** Returns an unexpired cached trending page for [offset], or null on miss. */
    fun getTrendingPage(offset: Int = 0): GiphySearchPage? = getKey(giphyTrendingCacheKey(offset))

    /** Stores a cached trending [page] for [offset] if [expectedGeneration] still matches. */
    fun putTrendingPage(
        offset: Int = 0,
        page: GiphySearchPage,
        expectedGeneration: Long? = null,
    ) {
        putKey(giphyTrendingCacheKey(offset), page, expectedGeneration)
    }

    /** Evicts all cached search and trending responses and advances the generation fence. */
    fun clear() {
        synchronized(lock) {
            generation += 1L
            entries.clear()
        }
    }

    private fun getKey(key: GiphyCacheKey?): GiphySearchPage? {
        if (key == null) return null
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredGiphyEntries(entries, now)
            entries[key]?.takeIf { now < it.expiresAtMillis }?.page
        }
    }

    private fun putKey(
        key: GiphyCacheKey?,
        page: GiphySearchPage,
        expectedGeneration: Long?,
    ) {
        if (key == null) return
        val now = nowMillis()
        synchronized(lock) {
            if (expectedGeneration == null || expectedGeneration == generation) {
                pruneExpiredGiphyEntries(entries, now)
                entries[key] = GiphyCacheEntry(page, now + ttlMillis)
                val iterator = entries.entries.iterator()
                while (entries.size > maxEntries && iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
        }
    }

    companion object {
        val shared = GiphySearchCache()

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
