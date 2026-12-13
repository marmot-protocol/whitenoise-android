package dev.ipf.whitenoise.android.media

/**
 * Bounded in-memory LRU + TTL store with a clear-generation fence. Callers holding external locks
 * may run compound operations through [withLock].
 */
internal class BoundedTtlLruCache<K, V>(
    private val ttlMillis: Long,
    private val maxEntries: Int,
    private val nowMillis: () -> Long,
) {
    private data class Entry<V>(
        val value: V,
        val expiresAtMillis: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<K, Entry<V>>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var generation: Long = 0L

    /** Runs [block] under the cache monitor so callers can compose compound operations. */
    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    /** Returns the clear generation, which [clear] increments. */
    fun currentGeneration(): Long = synchronized(lock) { generation }

    /** Returns the unexpired value for [key], refreshing its LRU position. */
    fun get(key: K): V? = synchronized(lock) { getLocked(key, nowMillis()) }

    /** Like [get] for callers already inside [withLock]; expects [now] from the same clock. */
    fun getLocked(
        key: K,
        now: Long = nowMillis(),
    ): V? {
        pruneExpiredLocked(now)
        return entries[key]?.takeIf { now < it.expiresAtMillis }?.value
    }

    /** Stores [value] unless [expectedGeneration] is set and no longer matches the clear generation. */
    fun put(
        key: K,
        value: V,
        expectedGeneration: Long? = null,
    ) {
        // Read the clock under the lock so a contended put cannot store an already-aged entry.
        synchronized(lock) {
            if (expectedGeneration == null || expectedGeneration == generation) putLocked(key, value, nowMillis())
        }
    }

    /** Like [put] without the generation check, for callers inside [withLock]; evicts eldest entries over capacity. */
    fun putLocked(
        key: K,
        value: V,
        now: Long = nowMillis(),
    ) {
        pruneExpiredLocked(now)
        entries[key] = Entry(value, now + ttlMillis)
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    /** Drops every entry, advances the generation, and runs [onClearLocked] under the same lock. */
    fun clear(onClearLocked: () -> Unit = {}) {
        synchronized(lock) {
            generation += 1L
            entries.clear()
            onClearLocked()
        }
    }

    /** Removes entries whose TTL has elapsed at [now]. */
    private fun pruneExpiredLocked(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMillis <= now) iterator.remove()
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}
