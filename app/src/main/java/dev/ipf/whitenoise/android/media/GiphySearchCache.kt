package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import java.util.Locale

/**
 * Bounded in-memory LRU + TTL cache for GIPHY search responses keyed by `(language, normalized query)`.
 * Reopening the picker or revisiting a recent query avoids repeating the JSON search call.
 */
internal class GiphySearchCache(
    ttlMillis: Long = DEFAULT_TTL_MILLIS,
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class CacheKey(
        val language: String,
        val query: String,
    )

    private val store = BoundedTtlLruCache<CacheKey, List<GiphySearchResult>>(ttlMillis, maxEntries, nowMillis)

    /** Captures the current clear generation so in-flight searches cannot repopulate after [clear]. */
    fun currentGeneration(): Long = store.currentGeneration()

    /** Returns unexpired cached results for normalized ([query], [language]), or null on miss. */
    fun get(
        query: String,
        language: String,
    ): List<GiphySearchResult>? = keyOf(query, language)?.let(store::get)

    /** Stores [results] for normalized ([query], [language]) if [expectedGeneration] still matches, trimming LRU. */
    fun put(
        query: String,
        language: String,
        results: List<GiphySearchResult>,
        expectedGeneration: Long? = null,
    ) {
        keyOf(query, language)?.let { store.put(it, results, expectedGeneration) }
    }

    /** Evicts all cached search responses and advances the generation fence. */
    fun clear() = store.clear()

    /** Normalizes [query] and [language] into a lookup key, or returns null for blank queries. */
    private fun keyOf(
        query: String,
        language: String,
    ): CacheKey? {
        val normalizedQuery = query.trim().lowercase(Locale.ROOT)
        if (normalizedQuery.isEmpty()) return null
        val normalizedLang = language.trim().lowercase(Locale.ROOT).ifBlank { "en" }
        return CacheKey(normalizedLang, normalizedQuery)
    }

    companion object {
        val shared = GiphySearchCache()
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
