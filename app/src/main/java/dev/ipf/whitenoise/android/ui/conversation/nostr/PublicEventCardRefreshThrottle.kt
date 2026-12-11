package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.whitenoise.android.core.NostrEventReference
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CoroutineScope

/**
 * Limits passive network refreshes of already-resolved public event cards across conversation
 * reopens. Immutable `note`/`nevent` references re-check infrequently (to observe NIP-09
 * deletions), addressable `naddr` references re-check more frequently per conversation snapshot
 * store, and uncached or failed cards always refresh immediately. Explicit user retries bypass
 * this throttle.
 *
 * Completion timestamps are recorded only after a refresh succeeds; in-flight slots are tracked
 * separately so a failed or cancelled refresh never suppresses a subsequent retry.
 */
internal class PublicEventCardRefreshThrottle(
    private val immutableLoadedIntervalNanos: Long = DEFAULT_IMMUTABLE_LOADED_INTERVAL_NANOS,
    private val addressableLoadedIntervalNanos: Long = DEFAULT_ADDRESSABLE_LOADED_INTERVAL_NANOS,
    private val settledMissIntervalNanos: Long = DEFAULT_SETTLED_MISS_INTERVAL_NANOS,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private data class ThrottleKey(
        val scopeKey: String,
        val referenceId: String,
    )

    private val lock = Any()
    private val completedAtNanos = LinkedHashMap<ThrottleKey, Long>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val inFlight = mutableSetOf<ThrottleKey>()

    /**
     * Reserves an in-flight refresh slot when [currentState] is stale or not yet resolved. Returns
     * false when this scoped reference was already refreshed within its TTL or is already in flight.
     */
    fun tryAcquire(
        scopeKey: String,
        reference: NostrEventReference,
        currentState: NostrEventCardState,
    ): Boolean {
        val intervalNanos = intervalFor(reference, currentState)
        if (intervalNanos <= 0L) return true
        val key = ThrottleKey(scopeKey, reference.stableId)
        val now = nanoTime()
        return synchronized(lock) {
            val previous = completedAtNanos[key]
            val fresh = previous != null && now - previous < intervalNanos
            if (fresh || key in inFlight) {
                false
            } else {
                inFlight.add(key)
                true
            }
        }
    }

    /** Completes an acquired slot; records the freshness timestamp only when [succeeded] is true. */
    fun finish(
        scopeKey: String,
        reference: NostrEventReference,
        succeeded: Boolean,
    ) {
        val key = ThrottleKey(scopeKey, reference.stableId)
        val now = if (succeeded) nanoTime() else 0L
        synchronized(lock) {
            inFlight.remove(key)
            if (succeeded) {
                recordLocked(key, now)
            }
        }
    }

    /** Records a completed refresh (for example after an explicit user retry). */
    fun recordSuccess(
        scopeKey: String,
        reference: NostrEventReference,
    ) {
        val key = ThrottleKey(scopeKey, reference.stableId)
        val now = nanoTime()
        synchronized(lock) {
            recordLocked(key, now)
        }
    }

    /** Clears all remembered refresh timestamps and in-flight entries (used in tests and account wipe). */
    fun clear() {
        synchronized(lock) {
            completedAtNanos.clear()
            inFlight.clear()
        }
    }

    private fun intervalFor(
        reference: NostrEventReference,
        state: NostrEventCardState,
    ): Long =
        when (state) {
            NostrEventCardState.Loading, NostrEventCardState.Failed -> 0L
            is NostrEventCardState.Loaded ->
                when (reference) {
                    is NostrEventReference.Event -> immutableLoadedIntervalNanos
                    is NostrEventReference.Address -> addressableLoadedIntervalNanos
                }
            NostrEventCardState.NotFound, NostrEventCardState.Invalid -> settledMissIntervalNanos
        }

    private fun recordLocked(
        key: ThrottleKey,
        nowNanos: Long,
    ) {
        completedAtNanos[key] = nowNanos
        val iterator = completedAtNanos.entries.iterator()
        while (completedAtNanos.size > capacity && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    companion object {
        /** Shared process-wide throttle for conversation event card resolvers. */
        val shared = PublicEventCardRefreshThrottle()

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        private const val NANOS_PER_MINUTE = 60L * 1_000_000_000L
        private const val DEFAULT_IMMUTABLE_LOADED_INTERVAL_NANOS = 60L * NANOS_PER_MINUTE
        private const val DEFAULT_ADDRESSABLE_LOADED_INTERVAL_NANOS = 15L * NANOS_PER_MINUTE
        private const val DEFAULT_SETTLED_MISS_INTERVAL_NANOS = 5L * NANOS_PER_MINUTE
        private const val DEFAULT_CAPACITY = 512
    }
}

/** Builds a conversation event card resolver seeded from [snapshots] and backed by the shared refresh throttle. */
@Suppress("MissingUseCall") // Ownership transfers to caller, which closes the resolver on disposal.
internal fun WhiteNoiseAppState.createPublicEventCardResolver(
    parentScope: CoroutineScope,
    accountRef: String?,
    snapshots: NostrEventCardSnapshots,
): NostrEventCardResolver =
    NostrEventCardResolver(
        parentScope = parentScope,
        readCached = { references -> readCachedPublicEventCards(accountRef, references) },
        refresh = { reference -> refreshPublicEventCard(accountRef, reference) },
        refreshAuthor = { loaded -> refreshPublicEventCardAuthor(loaded) },
        snapshots = snapshots,
    ).apply {
        refreshThrottle = PublicEventCardRefreshThrottle.shared
        refreshThrottleScope = "${accountRef.orEmpty()}:$runtimeGeneration"
    }
