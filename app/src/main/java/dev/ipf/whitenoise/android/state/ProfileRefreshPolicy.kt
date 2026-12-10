package dev.ipf.whitenoise.android.state

import android.os.SystemClock

/**
 * Freshness and backoff policy for passive kind-0 profile refreshes.
 *
 * Hydrated profiles already present in local storage are refreshed at most once per
 * [HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS], matching public event card author refreshes.
 * Missing profiles back off exponentially across [MISSING_PROFILE_BACKOFF_MILLIS] so
 * avatarless or unpublished pubkeys do not trigger relay queries every minute while newly
 * published profiles are still discovered promptly.
 */
internal object ProfileRefreshPolicy {
    const val HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS = 30L * 60L * 1_000L

    val MISSING_PROFILE_BACKOFF_MILLIS =
        longArrayOf(
            2L * 60L * 1_000L,
            5L * 60L * 1_000L,
            15L * 60L * 1_000L,
            30L * 60L * 1_000L,
        )

    fun createGate(): ProfileRefreshGate =
        ProfileRefreshGate(
            retryCooldownMillis = MISSING_PROFILE_BACKOFF_MILLIS.first(),
            hydratedCooldownMillis = HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS,
            missingBackoffMillis = MISSING_PROFILE_BACKOFF_MILLIS,
        )
}

/**
 * Short-lived cache for the active account's NIP-65 relay list during profile refresh bursts,
 * avoiding repeated native/SQLite reads for every member in a group roster.
 */
internal class ActiveAccountRelayCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lock = Any()
    private var cachedAccountRef: String? = null
    private var cachedRelays: List<String> = emptyList()
    private var expiresAtMillis: Long = 0L

    suspend fun getOrRead(
        accountRef: String?,
        read: suspend (String) -> List<String>,
    ): List<String> =
        if (accountRef == null) {
            emptyList()
        } else {
            val now = nowMillis()
            val hit =
                synchronized(lock) {
                    if (cachedAccountRef == accountRef && now < expiresAtMillis) cachedRelays else null
                }
            hit ?: read(accountRef).also { fresh ->
                val storedAt = nowMillis()
                synchronized(lock) {
                    cachedAccountRef = accountRef
                    cachedRelays = fresh
                    expiresAtMillis = storedAt + ttlMillis
                }
            }
        }

    fun clear() {
        synchronized(lock) {
            cachedAccountRef = null
            cachedRelays = emptyList()
            expiresAtMillis = 0L
        }
    }

    private companion object {
        const val DEFAULT_TTL_MILLIS = 60_000L
    }
}
