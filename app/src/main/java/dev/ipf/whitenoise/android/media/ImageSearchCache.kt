package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale

/**
 * Bounded LRU + TTL cache with in-flight deduplication for web image search queries.
 * When an owner coroutine is cancelled, waiting callers retry and assume ownership.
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

    fun get(query: String): List<ImageSearchResult>? = normalizeKey(query).takeIf(String::isNotEmpty)?.let(store::get)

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

    fun clear() = store.clear { inFlight.clear() }

    private fun normalizeKey(query: String): String = query.trim().lowercase(Locale.ROOT)

    companion object {
        val shared = ImageSearchCache()
        const val DEFAULT_TTL_MILLIS = 5L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 24
    }
}
