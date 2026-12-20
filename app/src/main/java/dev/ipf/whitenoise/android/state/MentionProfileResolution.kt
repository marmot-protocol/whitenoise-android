package dev.ipf.whitenoise.android.state

import java.util.concurrent.ConcurrentHashMap

/**
 * Result of a cache-only lookup in [NostrEntityAccountIdCache], distinguishing a cached null miss
 * from an absent key.
 */
internal sealed interface NostrEntityAccountIdLookup {
    data class Hit(
        val accountIdHex: String?,
    ) : NostrEntityAccountIdLookup

    data object Miss : NostrEntityAccountIdLookup
}

/**
 * Bounded LRU memo of the pure npub/nprofile bech32 to hex-pubkey conversion.
 *
 * This caches a string-to-string encoding result, not protocol data: the
 * mapping is a deterministic function of its key, so nothing here can go stale
 * and MDK stays the owner of identities, profiles and persistence. It exists so
 * message rendering converts each visible mention once instead of crossing the
 * binding on every recomposition.
 *
 * A null result is remembered only when [rememberMisses] is true. Production
 * decodes through the binding alone, where a miss is permanent. A test seam
 * resolver can answer differently over time, so its misses stay uncached.
 */
internal class NostrEntityAccountIdCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    registry: ScopedCacheRegistry? = null,
) {
    private val peekSnapshot = ConcurrentHashMap<String, String>()
    private val entries =
        object : LinkedHashMap<String, String?>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?): Boolean {
                val evict = size > maxEntries
                if (evict && eldest != null) peekSnapshot.remove(eldest.key)
                return evict
            }
        }

    init {
        registry?.register(
            object : ScopedCacheRegistration {
                override val name: String = "nostr-entity-account-ids"
                override val lock: Any = entries

                /** Clears all cached bech32-to-hex mappings under [entries] during account cache reset. */
                override fun clearLocked() {
                    entries.clear()
                    peekSnapshot.clear()
                }
            },
        )
    }

    /** Lock-free, non-mutating snapshot lookup of a cached non-null hex pubkey without altering LRU order (#5662). */
    fun peekNonNull(key: String): String? = peekSnapshot[key]

    /** Cache-only lookup that never invokes the native decoder on the caller's thread. */
    fun lookup(key: String): NostrEntityAccountIdLookup =
        synchronized(entries) {
            if (entries.containsKey(key)) {
                NostrEntityAccountIdLookup.Hit(entries[key])
            } else {
                NostrEntityAccountIdLookup.Miss
            }
        }

    /** Stores [value] for [key], remembering null only when [rememberMisses] is true and never clobbering a hit. */
    fun put(
        key: String,
        value: String?,
        rememberMisses: Boolean,
    ) {
        if (value != null || rememberMisses) {
            synchronized(entries) {
                if (value == null && entries[key] != null) return
                entries[key] = value
                if (value != null) peekSnapshot[key] = value
            }
        }
    }

    /**
     * Atomically stores [value] for [key] under [entries] only while [isCurrent] holds, never
     * overwriting an existing non-null mapping with null. Returns true when [value] is non-null
     * and replaces a missing or different entry.
     */
    fun putIfCurrent(
        key: String,
        value: String?,
        rememberMisses: Boolean,
        isCurrent: () -> Boolean,
    ): Boolean =
        synchronized(entries) {
            when {
                !isCurrent() -> false
                value == null && (!rememberMisses || entries[key] != null) -> false
                else -> {
                    val previous = entries[key]
                    entries[key] = value
                    if (value != null) peekSnapshot[key] = value
                    value != null && previous != value
                }
            }
        }

    /** Drops every cached bech32-to-hex mapping. */
    fun clear() {
        synchronized(entries) {
            entries.clear()
            peekSnapshot.clear()
        }
    }

    /** Returns the cached hex for [key], or runs [convert] once and keeps its answer. */
    fun resolve(
        key: String,
        rememberMisses: Boolean,
        convert: (String) -> String?,
    ): String? {
        synchronized(entries) {
            if (entries.containsKey(key)) return entries[key]
        }
        // Convert outside the lock: the binding call must not serialize readers.
        val converted = convert(key)
        put(key, converted, rememberMisses)
        return converted
    }

    val size: Int get() = synchronized(entries) { entries.size }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * Coalesces the profile fetches that a rendered mention asks for on a miss.
 *
 * Mention resolution runs while composing, so it must not start storage or
 * relay work inline. [request] hands the account to [defer], which runs the
 * fetch after the composition pass; repeated misses for one account before
 * that deferred call runs collapse into a single call to [fetch].
 */
internal class MentionProfileRequests(
    private val defer: (() -> Unit) -> Unit,
    private val fetch: (String) -> Unit,
) {
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun request(accountIdHex: String) {
        if (!pending.add(accountIdHex)) return
        defer {
            pending.remove(accountIdHex)
            fetch(accountIdHex)
        }
    }
}
