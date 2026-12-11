package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale

/**
 * Bounded LRU + TTL cache with in-flight deduplication for web image search queries so revisiting
 * or double-submitting a search term avoids repeating the DuckDuckGo token + JSON handshake.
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
    private val inFlight = mutableMapOf<String, CompletableDeferred<List<ImageSearchResult>>>()

    fun get(query: String): List<ImageSearchResult>? {
        val key = normalizeKey(query)
        val now = nowMillis()
        return if (key.isEmpty()) {
            null
        } else {
            synchronized(lock) {
                pruneExpiredLocked(now)
                entries[key]?.takeIf { now < it.expiresAtMillis }?.results
            }
        }
    }

    fun put(
        query: String,
        results: List<ImageSearchResult>,
    ) {
        val key = normalizeKey(query)
        if (key.isEmpty()) return
        val now = nowMillis()
        synchronized(lock) { putLocked(key, results, now) }
    }

    /** Returns cached results, joins an identical in-flight query, or runs [fetch] once. */
    suspend fun getOrLoad(
        query: String,
        fetch: suspend () -> List<ImageSearchResult>,
    ): List<ImageSearchResult> {
        val key = normalizeKey(query)
        if (key.isEmpty()) return fetch()
        val now = nowMillis()
        var cachedHit: List<ImageSearchResult>? = null
        var owner = false
        val deferred =
            synchronized(lock) {
                pruneExpiredLocked(now)
                cachedHit = entries[key]?.takeIf { now < it.expiresAtMillis }?.results
                if (cachedHit != null) {
                    null
                } else {
                    inFlight[key] ?: CompletableDeferred<List<ImageSearchResult>>().also { created ->
                        inFlight[key] = created
                        owner = true
                    }
                }
            }
        return cachedHit ?: if (!owner) {
            requireNotNull(deferred).await()
        } else {
            executeOwnerFetch(key, requireNotNull(deferred), fetch)
        }
    }

    @Suppress("TooGenericExceptionCaught") // Must complete waiting callers and release in-flight slot on any failure.
    private suspend fun executeOwnerFetch(
        key: String,
        deferred: CompletableDeferred<List<ImageSearchResult>>,
        fetch: suspend () -> List<ImageSearchResult>,
    ): List<ImageSearchResult> {
        var settled = false
        return try {
            val loaded = fetch()
            synchronized(lock) { putLocked(key, loaded, nowMillis()) }
            settled = true
            deferred.complete(loaded)
            loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            settled = true
            deferred.completeExceptionally(error)
            throw error
        } finally {
            synchronized(lock) {
                if (inFlight[key] === deferred) inFlight.remove(key)
            }
            if (!settled) deferred.cancel()
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            inFlight.clear()
        }
    }

    private fun putLocked(
        key: String,
        results: List<ImageSearchResult>,
        now: Long,
    ) {
        pruneExpiredLocked(now)
        entries[key] = Entry(results, now + ttlMillis)
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    private fun pruneExpiredLocked(nowMillis: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMillis <= nowMillis) {
                iterator.remove()
            }
        }
    }

    private fun normalizeKey(query: String): String = query.trim().lowercase(Locale.ROOT)

    companion object {
        val shared = ImageSearchCache()

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
