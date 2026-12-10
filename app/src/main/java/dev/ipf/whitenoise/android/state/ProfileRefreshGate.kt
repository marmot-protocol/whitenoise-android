package dev.ipf.whitenoise.android.state

internal class ProfileRefreshGate(
    private val retryCooldownMillis: Long,
    private val hydratedCooldownMillis: Long = retryCooldownMillis,
    private val missingBackoffMillis: LongArray = longArrayOf(retryCooldownMillis),
) {
    private val inFlight = mutableSetOf<String>()
    private val retryAfterMillis = mutableMapOf<String, Long>()
    private val consecutiveMisses =
        object : LinkedHashMap<String, Int>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > MAX_TRACKED_MISSES
        }

    @Synchronized
    fun tryStart(
        accountIdHex: String,
        nowMillis: Long,
    ): Boolean {
        pruneExpired(nowMillis)
        if (accountIdHex in inFlight) return false
        if (nowMillis < retryAfterMillis.getOrDefault(accountIdHex, 0L)) return false
        inFlight.add(accountIdHex)
        return true
    }

    @Synchronized
    fun finish(
        accountIdHex: String,
        nowMillis: Long,
        hydrated: Boolean = false,
    ) {
        inFlight.remove(accountIdHex)
        // Sweep elapsed cooldowns here too: tryStart is the only other place
        // that prunes, so on a gate that goes quiescent after a burst of
        // finish() calls (e.g. many distinct senders seen between tryStart
        // calls in a large group) the map would otherwise grow with one
        // never-evicted entry per distinct pubkey for the process lifetime
        // (see #230). Pruning on every finish keeps the retained set bounded
        // by the number of pubkeys with a *live* (unexpired) cooldown.
        pruneExpired(nowMillis)
        val cooldown =
            if (hydrated) {
                consecutiveMisses.remove(accountIdHex)
                hydratedCooldownMillis
            } else {
                val misses = consecutiveMisses.getOrDefault(accountIdHex, 0)
                val step = misses.coerceAtMost(missingBackoffMillis.lastIndex.coerceAtLeast(0))
                if (missingBackoffMillis.size > 1) {
                    consecutiveMisses[accountIdHex] = (misses + 1).coerceAtMost(missingBackoffMillis.lastIndex)
                }
                missingBackoffMillis.getOrElse(step) { retryCooldownMillis }
            }
        retryAfterMillis[accountIdHex] = nowMillis + cooldown
    }

    private fun pruneExpired(nowMillis: Long) {
        val iterator = retryAfterMillis.entries.iterator()
        while (iterator.hasNext()) {
            val (id, retryAfter) = iterator.next()
            if (retryAfter <= nowMillis) {
                iterator.remove()
                // Keep miss backoff step for active missing profiles while within a bounded window,
                // or drop once the max-step cooldown itself elapses.
                if (consecutiveMisses[id] == missingBackoffMillis.lastIndex) {
                    consecutiveMisses.remove(id)
                }
            }
        }
    }

    @Synchronized
    internal fun retainedCooldownCount(): Int = retryAfterMillis.size

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_TRACKED_MISSES = 4096
    }
}
