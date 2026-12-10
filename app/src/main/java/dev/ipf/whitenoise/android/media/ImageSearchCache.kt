package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import java.util.Locale

/**
 * Bounded LRU + TTL cache for web image search queries so revisiting a search term while picking a
 * group or profile image avoids repeating the two-step DuckDuckGo token + JSON handshake.
 */
internal class ImageSearchCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Entry(
        val results: List<ImageSearchResult>,
        val expiresAtMillis: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    fun get(query: String): List<ImageSearchResult>? {
        val key = query.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return null
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            entries[key]?.takeIf { now < it.expiresAtMillis }?.results
        }
    }

    fun put(
        query: String,
        results: List<ImageSearchResult>,
    ) {
        val key = query.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return
        val now = nowMillis()
        synchronized(lock) {
            pruneExpiredLocked(now)
            entries[key] = Entry(results, now + ttlMillis)
            val iterator = entries.entries.iterator()
            while (entries.size > maxEntries && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    private fun pruneExpiredLocked(nowMillis: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMillis <= nowMillis) {
                iterator.remove()
            }
        }
    }

    companion object {
        val shared = ImageSearchCache()

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
