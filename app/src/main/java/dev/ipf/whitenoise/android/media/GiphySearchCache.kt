package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import java.util.Locale

/**
 * Bounded in-memory LRU + TTL cache for GIPHY search responses keyed by `(language, normalized query)`.
 * Reopening the picker or revisiting a recent query avoids repeating the JSON search call.
 */
internal class GiphySearchCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class CacheKey(
        val language: String,
        val query: String,
    )

    private data class Entry(
        val results: List<GiphySearchResult>,
        val expiresAtMillis: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<CacheKey, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var generation = 0L

    /** Captures the current clear generation so in-flight searches cannot repopulate after [clear]. */
    fun currentGeneration(): Long = synchronized(lock) { generation }

    /** Returns unexpired cached results for normalized ([query], [language]), or null on miss. */
    fun get(
        query: String,
        language: String,
    ): List<GiphySearchResult>? {
        val key = keyOf(query, language) ?: return null
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            entries[key]?.takeIf { now < it.expiresAtMillis }?.results
        }
    }

    /** Stores [results] for normalized ([query], [language]) if [expectedGeneration] still matches, trimming LRU. */
    fun put(
        query: String,
        language: String,
        results: List<GiphySearchResult>,
        expectedGeneration: Long? = null,
    ) {
        val key = keyOf(query, language) ?: return
        val now = nowMillis()
        synchronized(lock) {
            if (expectedGeneration == null || expectedGeneration == generation) {
                pruneExpiredLocked(now)
                entries[key] = Entry(results, now + ttlMillis)
                val iterator = entries.entries.iterator()
                while (entries.size > maxEntries && iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
        }
    }

    /** Evicts all cached search responses and advances the generation fence. */
    fun clear() {
        synchronized(lock) {
            generation += 1L
            entries.clear()
        }
    }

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

    /** Drops expired entries while holding [lock]. */
    private fun pruneExpiredLocked(nowMillis: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMillis <= nowMillis) {
                iterator.remove()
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
