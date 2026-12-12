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

    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun get(key: K): V? = synchronized(lock) { getLocked(key, nowMillis()) }

    fun getLocked(
        key: K,
        now: Long = nowMillis(),
    ): V? {
        pruneExpiredLocked(now)
        return entries[key]?.takeIf { now < it.expiresAtMillis }?.value
    }

    fun put(
        key: K,
        value: V,
        expectedGeneration: Long? = null,
    ) {
        val now = nowMillis()
        synchronized(lock) {
            if (expectedGeneration == null || expectedGeneration == generation) putLocked(key, value, now)
        }
    }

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

    fun clear(onClearLocked: () -> Unit = {}) {
        synchronized(lock) {
            generation += 1L
            entries.clear()
            onClearLocked()
        }
    }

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
