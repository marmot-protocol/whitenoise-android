package dev.ipf.whitenoise.android.state

/**
 * Small access-order LRU for process-lifetime metadata caches.
 *
 * Callers decide their own synchronization; this class intentionally mirrors a
 * mutable map's tiny surface without adding another lock layer.
 */
internal class BoundedEntryCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val onEvict: ((K) -> Unit)? = null,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive, was $maxEntries" }
    }

    private val entries =
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
                val evict = size > maxEntries
                if (evict && eldest != null) onEvict?.invoke(eldest.key)
                return evict
            }
        }

    operator fun get(key: K): V? = entries[key]

    fun put(
        key: K,
        value: V,
    ): V? = entries.put(key, value)

    fun getOrPut(
        key: K,
        defaultValue: () -> V,
    ): V = entries.getOrPut(key, defaultValue)

    fun remove(key: K): V? = entries.remove(key)

    fun removeAll(predicate: (K) -> Boolean): Boolean = entries.keys.removeAll(predicate)

    fun containsKey(key: K): Boolean = entries.containsKey(key)

    fun clear() {
        entries.clear()
    }

    fun size(): Int = entries.size
}
