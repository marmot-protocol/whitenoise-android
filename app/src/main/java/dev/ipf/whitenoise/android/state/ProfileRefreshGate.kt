package dev.ipf.whitenoise.android.state

private typealias MissEntry = MutableMap.MutableEntry<String, Int>

internal class ProfileRefreshGate(
    private val retryCooldownMillis: Long,
    private val hydratedCooldownMillis: Long = retryCooldownMillis,
    private val missingBackoffMillis: LongArray = longArrayOf(retryCooldownMillis),
    private val isCurrent: (ProfileRefreshOwner) -> Boolean = { true },
) {
    private val inFlight = mutableSetOf<Pair<String, ProfileRefreshOwner?>>()
    private val retryAfterMillis = mutableMapOf<String, Long>()

    private class PendingVerification(
        val owner: ProfileRefreshOwner,
        val checkedRoutes: List<String>,
        val expires: Long,
        val rosterRetryAt: Long,
    )

    private val unverified = linkedMapOf<String, PendingVerification>()
    private val consecutiveMisses =
        object : LinkedHashMap<String, Int>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MissEntry?): Boolean = size > MAX_TRACKED_MISSES
        }

    /** A cache-only answer is displayable, but does not prove that a relay returned this author. */
    @Synchronized
    fun deferVerification(
        id: String,
        nowMillis: Long,
        owner: ProfileRefreshOwner,
        checkedRoutes: List<String>? = null,
    ) {
        inFlight.remove(id to owner)
        if (!isCurrent(owner)) return
        pruneExpired(nowMillis)
        // One short recheck per normal refresh interval. Repeated ambiguity must not turn a
        // steady roster into a full set of single-profile requests every few minutes.
        val previous = unverified[id]?.takeIf { it.owner == owner && nowMillis < it.expires }
        val expires = previous?.expires ?: (nowMillis + hydratedCooldownMillis)
        retryAfterMillis[id] = expires
        unverified[id] =
            PendingVerification(
                owner,
                previous?.checkedRoutes ?: checkedRoutes.orEmpty(),
                expires,
                if (previous == null) nowMillis + retryCooldownMillis else expires,
            )
        if (unverified.size > MAX_TRACKED_MISSES) unverified.remove(unverified.keys.first())
    }

    /** Only retry ambiguous results from the same account and cache lifetime. */
    @Synchronized
    fun needsVerification(
        id: String,
        owner: ProfileRefreshOwner,
    ): Boolean = unverified[id]?.owner == owner

    /** Preserve the normal cooldown for read-only routes already queried alongside an ambiguous batch. */
    @Synchronized
    fun checkedRoutes(
        id: String,
        owner: ProfileRefreshOwner,
        nowMillis: Long,
    ): List<String> = unverified[id]?.takeIf { it.owner == owner && nowMillis < it.expires }?.checkedRoutes.orEmpty()

    /**
     * Reserves an in-flight refresh slot for [accountIdHex] if not already running for [owner] or cooling down. One
     * still queued for an earlier owner does not count, since it ends without asking anything.
     * Only a [roster] batch may use the short recheck. Timeline lookups retain the hydrated cooldown.
     */
    @Synchronized
    fun tryStart(
        accountIdHex: String,
        nowMillis: Long,
        owner: ProfileRefreshOwner? = null,
        roster: Boolean = false,
    ): Boolean {
        pruneExpired(nowMillis)
        if (accountIdHex to owner in inFlight) return false
        // A newly active roster may also recheck at the short interval. The previous account's
        // checked routes remain private to its owner and never suppress this account's read relays.
        val retryAt =
            unverified[accountIdHex]
                ?.takeIf { roster && nowMillis < it.expires }
                ?.rosterRetryAt ?: retryAfterMillis.getOrDefault(accountIdHex, 0L)
        if (nowMillis < retryAt) return false
        inFlight.add(accountIdHex to owner)
        return true
    }

    /**
     * Releases the reservation even after an account switch. Only a current owner may update the shared cooldown.
     *
     * Hydrated profiles reset miss backoff and use [hydratedCooldownMillis]; normal unhydrated
     * completions advance [consecutiveMisses] through [missingBackoffMillis]; failed or cancelled
     * attempts ([failed] = true) keep the current backoff step so offline stretches never penalize
     * recovery after connectivity returns. One that [asked] no relay leaves the cooldown as it was.
     */
    @Synchronized
    fun finish(
        accountIdHex: String,
        nowMillis: Long,
        hydrated: Boolean = false,
        failed: Boolean = false,
        owner: ProfileRefreshOwner? = null,
        asked: Boolean = true,
    ) {
        inFlight.remove(accountIdHex to owner)
        // Sweep elapsed cooldowns here too: tryStart is the only other place
        // that prunes, so on a gate that goes quiescent after a burst of
        // finish() calls (e.g. many distinct senders seen between tryStart
        // calls in a large group) the map would otherwise grow with one
        // never-evicted entry per distinct pubkey for the process lifetime
        // (see #230). Pruning on every finish keeps the retained set bounded
        // by the number of pubkeys with a *live* (unexpired) cooldown.
        pruneExpired(nowMillis)
        if (!asked || (owner != null && !isCurrent(owner))) return
        // A completed retry, even a failed one, consumes the roster-only early window.
        unverified.remove(accountIdHex)
        val cooldown =
            if (hydrated) {
                consecutiveMisses.remove(accountIdHex)
                hydratedCooldownMillis
            } else {
                val misses = consecutiveMisses.getOrDefault(accountIdHex, 0)
                val step = misses.coerceAtMost(missingBackoffMillis.lastIndex.coerceAtLeast(0))
                if (!failed && missingBackoffMillis.size > 1) {
                    consecutiveMisses[accountIdHex] = (misses + 1).coerceAtMost(missingBackoffMillis.lastIndex)
                }
                missingBackoffMillis.getOrElse(step) { retryCooldownMillis }
            }
        retryAfterMillis[accountIdHex] = nowMillis + cooldown
    }

    /** Drops elapsed cooldown entries to keep the map bounded to active windows. */
    private fun pruneExpired(nowMillis: Long) {
        retryAfterMillis.entries.removeAll { (_, retryAfter) -> retryAfter <= nowMillis }
    }

    /** Returns the number of currently active cooldown entries (for unit tests). */
    @Synchronized
    internal fun retainedCooldownCount(): Int = retryAfterMillis.size

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_TRACKED_MISSES = 4096
    }
}
