package dev.ipf.whitenoise.android.core

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Outcome of an Android-owned directory lookup (NIP-05 or LUD-16), separating definitive
 * responses parsed from a received HTTP document from transient transport failures.
 *
 * Only [Found] and [DefinitiveMissing] are eligible for caching; [TransientFailure] is never
 * stored so temporary offline stretches or timeouts never poison subsequent retries.
 */
internal sealed interface DirectoryLookupOutcome<out T> {
    /** A valid, positive response parsed from the well-known endpoint. */
    data class Found<out T>(
        val value: T,
    ) : DirectoryLookupOutcome<T>

    /** A definitive negative parsed from a received well-known document (e.g., unknown user or invalid schema). */
    data object DefinitiveMissing : DirectoryLookupOutcome<Nothing>

    /** A transient network, timeout, or non-2xx transport failure that must not be cached. */
    data object TransientFailure : DirectoryLookupOutcome<Nothing>
}

/**
 * Bounded in-memory LRU + TTL cache with single-flight in-flight deduplication for Android's
 * current HTTPS `.well-known` directory lookups (NIP-05 and LUD-16).
 *
 * Interim host-side RAM cache only (no disk persistence, cleared on sign-out/wipe); intended to
 * be retired once shared NIP-05 lookup moves into MarmotKit (`marmot-protocol/mdk#2146`).
 *
 * [DirectoryLookupOutcome.Found] stays fresh for [positiveTtlMillis],
 * [DirectoryLookupOutcome.DefinitiveMissing] for [negativeTtlMillis], and
 * [DirectoryLookupOutcome.TransientFailure] is never cached. If the coroutine that owns an
 * in-flight lookup is cancelled, joined callers re-enter and run their own fetch instead of
 * failing with a foreign cancellation.
 */
internal class DirectoryLookupCache<T>(
    private val positiveTtlMillis: Long = DEFAULT_POSITIVE_TTL_MILLIS,
    private val negativeTtlMillis: Long = DEFAULT_NEGATIVE_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Entry<T>(
        val outcome: DirectoryLookupOutcome<T>,
        val expiresAtMillis: Long,
    )

    private sealed interface FlightOutcome<out T> {
        data class Settled<out T>(
            val outcome: DirectoryLookupOutcome<T>,
        ) : FlightOutcome<T>

        data object OwnerCancelled : FlightOutcome<Nothing>
    }

    private sealed interface LookupPlan<T> {
        data class Cached<T>(
            val outcome: DirectoryLookupOutcome<T>,
        ) : LookupPlan<T>

        data class Join<T>(
            val deferred: CompletableDeferred<FlightOutcome<T>>,
        ) : LookupPlan<T>

        data class Own<T>(
            val deferred: CompletableDeferred<FlightOutcome<T>>,
        ) : LookupPlan<T>
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry<T>>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val inFlight = HashMap<String, CompletableDeferred<FlightOutcome<T>>>()

    /** Returns an unexpired cached outcome for [key] without triggering a fetch, or null on miss. */
    fun peek(key: String): DirectoryLookupOutcome<T>? {
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            entries[key]?.takeIf { now < it.expiresAtMillis }?.outcome
        }
    }

    /**
     * Returns an unexpired cached outcome for [key], joins an active in-flight lookup, or runs
     * [resolve] once for all concurrent callers. Retries cleanly if a joined owner is cancelled.
     */
    suspend fun getOrResolve(
        key: String,
        resolve: suspend () -> DirectoryLookupOutcome<T>,
    ): DirectoryLookupOutcome<T> {
        var resolved: DirectoryLookupOutcome<T>? = null
        while (resolved == null) {
            resolved =
                when (val plan = planLookup(key)) {
                    is LookupPlan.Cached -> plan.outcome
                    is LookupPlan.Own -> executeOwner(key, plan.deferred, resolve)
                    is LookupPlan.Join -> {
                        when (val joined = plan.deferred.await()) {
                            is FlightOutcome.Settled -> joined.outcome
                            FlightOutcome.OwnerCancelled -> {
                                currentCoroutineContext().ensureActive()
                                null
                            }
                        }
                    }
                }
        }
        return resolved
    }

    /** Atomically selects a fresh cache hit, an existing in-flight slot to join, or a new slot to own. */
    private fun planLookup(key: String): LookupPlan<T> {
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            val cached = entries[key]
            if (cached != null && now < cached.expiresAtMillis) {
                LookupPlan.Cached(cached.outcome)
            } else {
                val existing = inFlight[key]
                if (existing != null) {
                    LookupPlan.Join(existing)
                } else {
                    CompletableDeferred<FlightOutcome<T>>().let { created ->
                        inFlight[key] = created
                        LookupPlan.Own(created)
                    }
                }
            }
        }
    }

    /** Executes [resolve] for the slot owner, caches definitive outcomes, and hands off waiters on cancellation. */
    @Suppress("TooGenericExceptionCaught") // Re-propagates any failure to joined waiters before releasing slot.
    private suspend fun executeOwner(
        key: String,
        deferred: CompletableDeferred<FlightOutcome<T>>,
        resolve: suspend () -> DirectoryLookupOutcome<T>,
    ): DirectoryLookupOutcome<T> {
        var settled = false
        return try {
            val outcome = resolve()
            val finishedAt = nowMillis()
            val ttl = ttlFor(outcome)
            synchronized(lock) {
                val owned = inFlight[key] === deferred
                if (owned) inFlight.remove(key)
                if (owned && ttl > 0L) {
                    entries[key] = Entry(outcome, finishedAt + ttl)
                    trimToCapacityLocked()
                }
            }
            settled = true
            deferred.complete(FlightOutcome.Settled(outcome))
            outcome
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
            if (!settled) deferred.complete(FlightOutcome.OwnerCancelled)
        }
    }

    /** Returns the cache TTL for [outcome], returning 0 for transient failures so they are never stored. */
    private fun ttlFor(outcome: DirectoryLookupOutcome<T>): Long =
        when (outcome) {
            is DirectoryLookupOutcome.Found -> positiveTtlMillis
            DirectoryLookupOutcome.DefinitiveMissing -> negativeTtlMillis
            DirectoryLookupOutcome.TransientFailure -> 0L
        }

    /** Evicts all cached entries and detaches any active in-flight slots, typically on sign-out or wipe. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            inFlight.clear()
        }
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

    /** Evicts least-recently-used entries while holding [lock] until size is within [maxEntries]. */
    private fun trimToCapacityLocked() {
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    companion object {
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        const val DEFAULT_POSITIVE_TTL_MILLIS = 15L * 60L * 1_000L
        const val DEFAULT_NEGATIVE_TTL_MILLIS = 2L * 60L * 1_000L
        const val DEFAULT_MAX_ENTRIES = 256
    }
}
