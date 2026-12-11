package dev.ipf.whitenoise.android.core

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * Bounded LRU + TTL cache with single-flight in-flight deduplication for Android-owned directory
 * lookups such as NIP-05 and LUD-16 verification.
 *
 * Positive results stay fresh for [positiveTtlMillis] and negative results for [negativeTtlMillis]
 * so reopening a profile or zap surface reuses the recent lookup without repeated HTTPS handshakes.
 */
internal class DirectoryLookupCache<T>(
    private val positiveTtlMillis: Long = DEFAULT_POSITIVE_TTL_MILLIS,
    private val negativeTtlMillis: Long = DEFAULT_NEGATIVE_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val isPositive: (T) -> Boolean,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Entry<T>(
        val value: T,
        val expiresAtMillis: Long,
    )

    private sealed interface LookupPlan<T> {
        data class Cached<T>(
            val value: T,
        ) : LookupPlan<T>

        data class Join<T>(
            val deferred: CompletableDeferred<T>,
        ) : LookupPlan<T>

        data class Own<T>(
            val deferred: CompletableDeferred<T>,
        ) : LookupPlan<T>
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry<T>>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val inFlight = HashMap<String, CompletableDeferred<T>>()

    suspend fun getOrResolve(
        key: String,
        resolve: suspend () -> T,
    ): T =
        when (val plan = planLookup(key)) {
            is LookupPlan.Cached -> plan.value
            is LookupPlan.Join -> plan.deferred.await()
            is LookupPlan.Own -> executeOwner(key, plan.deferred, resolve)
        }

    private fun planLookup(key: String): LookupPlan<T> {
        val now = nowMillis()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            val cached = entries[key]
            if (cached != null && now < cached.expiresAtMillis) {
                LookupPlan.Cached(cached.value)
            } else {
                val existing = inFlight[key]
                if (existing != null) {
                    LookupPlan.Join(existing)
                } else {
                    CompletableDeferred<T>().let { created ->
                        inFlight[key] = created
                        LookupPlan.Own(created)
                    }
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Re-propagates any failure to joined waiters before releasing slot.
    private suspend fun executeOwner(
        key: String,
        deferred: CompletableDeferred<T>,
        resolve: suspend () -> T,
    ): T {
        var settled = false
        return try {
            val value = resolve()
            val finishedAt = nowMillis()
            val ttl = if (isPositive(value)) positiveTtlMillis else negativeTtlMillis
            synchronized(lock) {
                if (inFlight[key] === deferred) inFlight.remove(key)
                if (ttl > 0L) {
                    entries[key] = Entry(value, finishedAt + ttl)
                    trimToCapacityLocked()
                }
            }
            settled = true
            deferred.complete(value)
            value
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

    private fun pruneExpiredLocked(nowMillis: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMillis <= nowMillis) {
                iterator.remove()
            }
        }
    }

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
