package dev.ipf.whitenoise.android.core

import java.util.Locale
import javax.net.ssl.SSLSocketFactory

private typealias SocketEntry = MutableMap.MutableEntry<SniPinningSocketFactoryCache.Key, SSLSocketFactory>

/**
 * Bounded LRU cache of [SniPinningSslSocketFactory] instances keyed by `(delegate, lowercase host)`.
 *
 * Android's `HttpsURLConnection` / Conscrypt connection pool keys pooled connections by the
 * `SSLSocketFactory` instance equality. Reusing the wrapper for the same delegate and host avoids
 * per-request TLS wrapper allocations and allows TLS session / connection reuse across repeated
 * fetches to the same host while keeping strict per-host SNI pinning intact.
 */
internal object SniPinningSocketFactoryCache {
    private const val INITIAL_CAPACITY = 16
    private const val LOAD_FACTOR = 0.75f
    private const val MAX_ENTRIES = 64

    internal data class Key(
        val delegate: SSLSocketFactory,
        val host: String,
    )

    private val lock = Any()
    private val cache =
        object : LinkedHashMap<Key, SSLSocketFactory>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: SocketEntry?): Boolean = size > MAX_ENTRIES
        }

    fun forHost(
        delegate: SSLSocketFactory,
        host: String,
    ): SSLSocketFactory {
        val normalizedHost = host.lowercase(Locale.ROOT)
        val key = Key(delegate, normalizedHost)
        return synchronized(lock) {
            cache.getOrPut(key) { SniPinningSslSocketFactory(delegate, normalizedHost) }
        }
    }

    internal fun clearForTests() {
        synchronized(lock) { cache.clear() }
    }
}
