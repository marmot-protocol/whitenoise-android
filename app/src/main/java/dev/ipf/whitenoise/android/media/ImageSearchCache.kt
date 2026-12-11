package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale

/**
 * Bounded LRU + TTL cache with in-flight deduplication for web image search queries so revisiting
 * or double-submitting a search term avoids repeating the DuckDuckGo token + JSON handshake.
 *
 * When an owner coroutine is cancelled while another caller is waiting on the same query, the
 * waiter is signalled to retry and assume ownership rather than having its own coroutine cancelled.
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

    private sealed interface FlightOutcome {
        data class Value(
            val results: List<ImageSearchResult>,
        ) : FlightOutcome

        data class Failed(
            val error: Throwable,
        ) : FlightOutcome

        data object OwnerCancelled : FlightOutcome
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val inFlight = mutableMapOf<String, CompletableDeferred<FlightOutcome>>()
    private var generation: Long = 0L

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
        while (true) {
            val step = acquireSlot(key)
            val resolved =
                when (step) {
                    is SlotStep.Cached -> step.results
                    is SlotStep.Owner -> executeOwnerFetch(key, step.deferred, step.generation, fetch)
                    is SlotStep.Waiter -> awaitFlight(step.deferred)
                }
            if (resolved != null) return resolved
        }
    }

    private sealed interface SlotStep {
        data class Cached(
            val results: List<ImageSearchResult>,
        ) : SlotStep

        data class Owner(
            val deferred: CompletableDeferred<FlightOutcome>,
            val generation: Long,
        ) : SlotStep

        data class Waiter(
            val deferred: CompletableDeferred<FlightOutcome>,
        ) : SlotStep
    }

    private fun acquireSlot(key: String): SlotStep {
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            val cached = entries[key]?.takeIf { now < it.expiresAtMillis }?.results
            when {
                cached != null -> SlotStep.Cached(cached)
                inFlight[key] != null -> SlotStep.Waiter(requireNotNull(inFlight[key]))
                else ->
                    CompletableDeferred<FlightOutcome>()
                        .also { inFlight[key] = it }
                        .let { deferred -> SlotStep.Owner(deferred, generation) }
            }
        }
    }

    private suspend fun awaitFlight(deferred: CompletableDeferred<FlightOutcome>): List<ImageSearchResult>? =
        when (val outcome = deferred.await()) {
            is FlightOutcome.Value -> outcome.results
            is FlightOutcome.Failed -> throw outcome.error
            FlightOutcome.OwnerCancelled -> null
        }

    @Suppress("TooGenericExceptionCaught") // Must signal waiting callers and release in-flight slot on any failure.
    private suspend fun executeOwnerFetch(
        key: String,
        deferred: CompletableDeferred<FlightOutcome>,
        ownerGeneration: Long,
        fetch: suspend () -> List<ImageSearchResult>,
    ): List<ImageSearchResult> {
        var settled = false
        return try {
            val loaded = fetch()
            synchronized(lock) {
                if (generation == ownerGeneration) {
                    putLocked(key, loaded, nowMillis())
                }
            }
            settled = true
            deferred.complete(FlightOutcome.Value(loaded))
            loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            settled = true
            deferred.complete(FlightOutcome.Failed(error))
            throw error
        } finally {
            synchronized(lock) {
                if (inFlight[key] === deferred) inFlight.remove(key)
            }
            if (!settled) deferred.complete(FlightOutcome.OwnerCancelled)
        }
    }

    fun clear() {
        synchronized(lock) {
            generation++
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
