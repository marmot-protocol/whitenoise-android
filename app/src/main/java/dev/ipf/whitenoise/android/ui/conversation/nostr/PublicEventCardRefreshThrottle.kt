package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.whitenoise.android.core.NostrEventReference
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CoroutineScope

/**
 * Limits passive network refreshes of already-resolved public event cards across conversation
 * reopens. Immutable `note`/`nevent` references only re-check infrequently (to observe NIP-09
 * deletions), addressable `naddr` references re-check more frequently for newer revisions, and
 * uncached or failed cards always refresh immediately. Explicit user retries bypass this throttle.
 */
internal class PublicEventCardRefreshThrottle(
    private val immutableLoadedIntervalNanos: Long = DEFAULT_IMMUTABLE_LOADED_INTERVAL_NANOS,
    private val addressableLoadedIntervalNanos: Long = DEFAULT_ADDRESSABLE_LOADED_INTERVAL_NANOS,
    private val settledMissIntervalNanos: Long = DEFAULT_SETTLED_MISS_INTERVAL_NANOS,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val lastRefreshNanos = LinkedHashMap<String, Long>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    /**
     * Reserves a refresh slot when [currentState] is stale or not yet resolved. Returns false when
     * a passive refresh should be skipped because this reference was already refreshed within its TTL.
     */
    fun tryAcquire(
        reference: NostrEventReference,
        currentState: NostrEventCardState,
    ): Boolean {
        val intervalNanos = intervalFor(reference, currentState)
        val key = reference.stableId
        val now = nanoTime()
        return synchronized(lastRefreshNanos) {
            val previous = lastRefreshNanos[key]
            if (intervalNanos > 0L && previous != null && now - previous < intervalNanos) {
                false
            } else {
                recordLocked(key, now)
                true
            }
        }
    }

    /** Records a completed refresh (for example after an explicit user retry). */
    fun recordSuccess(reference: NostrEventReference) {
        val now = nanoTime()
        synchronized(lastRefreshNanos) {
            recordLocked(reference.stableId, now)
        }
    }

    /** Releases a slot after failure or cancellation so the next open retries immediately. */
    fun release(reference: NostrEventReference) {
        synchronized(lastRefreshNanos) {
            lastRefreshNanos.remove(reference.stableId)
        }
    }

    /** Clears all remembered refresh timestamps (used in tests and account wipe). */
    fun clear() {
        synchronized(lastRefreshNanos) {
            lastRefreshNanos.clear()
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
        key: String,
        nowNanos: Long,
    ) {
        lastRefreshNanos[key] = nowNanos
        val iterator = lastRefreshNanos.entries.iterator()
        while (lastRefreshNanos.size > capacity && iterator.hasNext()) {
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
    }
