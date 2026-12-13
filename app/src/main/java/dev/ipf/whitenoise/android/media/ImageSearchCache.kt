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
    ttlMillis: Long = DEFAULT_TTL_MILLIS,
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private sealed interface FlightOutcome {
        data class Value(
            val results: List<ImageSearchResult>,
        ) : FlightOutcome

        data class Failed(
            val error: Throwable,
        ) : FlightOutcome

        data object OwnerCancelled : FlightOutcome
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

    private val store = BoundedTtlLruCache<String, List<ImageSearchResult>>(ttlMillis, maxEntries, nowMillis)
    private val inFlight = mutableMapOf<String, CompletableDeferred<FlightOutcome>>()

    /** Returns unexpired cached results for the normalized [query], or null on miss or blank query. */
    fun get(query: String): List<ImageSearchResult>? = normalizeKey(query).takeIf(String::isNotEmpty)?.let(store::get)

    /** Stores [results] for the normalized [query]; blank queries are ignored. */
    fun put(
        query: String,
        results: List<ImageSearchResult>,
    ) {
        normalizeKey(query).takeIf(String::isNotEmpty)?.let { store.put(it, results) }
    }

    /** Returns cached results, joins an identical in-flight query, or runs [fetch] once. */
    suspend fun getOrLoad(
        query: String,
        fetch: suspend () -> List<ImageSearchResult>,
    ): List<ImageSearchResult> {
        val key = normalizeKey(query)
        if (key.isEmpty()) return fetch()
        while (true) {
            val resolved =
                when (val step = acquireSlot(key)) {
                    is SlotStep.Cached -> step.results
                    is SlotStep.Owner -> executeOwnerFetch(key, step.deferred, step.generation, fetch)
                    is SlotStep.Waiter -> awaitFlight(step.deferred)
                }
            if (resolved != null) return resolved
        }
    }

    /** Atomically picks the next step: cached hit, wait on an identical in-flight query, or become its owner. */
    private fun acquireSlot(key: String): SlotStep =
        store.withLock {
            val cached = store.getLocked(key)
            when {
                cached != null -> SlotStep.Cached(cached)
                inFlight[key] != null -> SlotStep.Waiter(requireNotNull(inFlight[key]))
                else ->
                    CompletableDeferred<FlightOutcome>()
                        .also { inFlight[key] = it }
                        .let { deferred -> SlotStep.Owner(deferred, store.currentGeneration()) }
            }
        }

    /** Waits for the owner's outcome; returns null when the owner was cancelled so the caller retries. */
    private suspend fun awaitFlight(deferred: CompletableDeferred<FlightOutcome>): List<ImageSearchResult>? =
        when (val outcome = deferred.await()) {
            is FlightOutcome.Value -> outcome.results
            is FlightOutcome.Failed -> throw outcome.error
            FlightOutcome.OwnerCancelled -> null
        }

    /** Runs [fetch] as flight owner, caching only if the clear generation still matches [ownerGeneration]. */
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
            store.put(key, loaded, expectedGeneration = ownerGeneration)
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
            store.withLock { if (inFlight[key] === deferred) inFlight.remove(key) }
            if (!settled) deferred.complete(FlightOutcome.OwnerCancelled)
        }
    }

    /** Evicts all cached results, advances the generation fence, and drops in-flight slots. */
    fun clear() = store.clear { inFlight.clear() }

    /** Normalizes [query] into a lowercase trimmed cache key. */
    private fun normalizeKey(query: String): String = query.trim().lowercase(Locale.ROOT)

    companion object {
        val shared = ImageSearchCache()
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
