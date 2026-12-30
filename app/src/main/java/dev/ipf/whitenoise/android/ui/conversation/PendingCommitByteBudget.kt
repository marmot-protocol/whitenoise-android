package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.CompletableDeferred

internal const val MAX_PENDING_COMMIT_BYTES = ConversationController.MEDIA_RETAINED_MAX_BYTES

/** Mutable per-read byte reservation owned exclusively by [PendingCommitByteBudget]'s lock. */
internal class CommitByteReservation internal constructor(
    private val budget: PendingCommitByteBudget,
    internal var bytes: Long,
) {
    internal var released: Boolean = false

    /** Swaps an initial follower estimate for the actual in-memory [actualBytes] held until commit. */
    fun update(actualBytes: Long) = budget.update(this, actualBytes)

    /** Releases all held bytes and wakes paused followers; safe to call multiple times. */
    fun release() = budget.release(this)
}

/**
 * Per-lane byte budget bounding uncommitted in-memory payloads and in-flight follower reads behind a stalled head
 * item. The current lane head ([isHead]) always proceeds immediately without waiting on followers (breaking any
 * head-vs-follower deadlock), while followers reserve conservative headroom ([followerEstimateBytes]) after
 * acquiring a lane read permit so bursts cannot stampede past [maxBytes].
 */
internal class PendingCommitByteBudget(
    private val maxBytes: Long = MAX_PENDING_COMMIT_BYTES,
) {
    private val lock = Any()
    private var reservedBytes: Long = 0L
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    private val followerEstimateBytes: Long = (maxBytes / 2L).coerceAtLeast(1L)

    /**
     * Reserves [followerEstimateBytes] for a follower read, or returns a zero-cost reservation when [isHead] is true.
     * Returns null when a follower must wait for headroom before starting provider I/O.
     */
    fun tryReserveRead(isHead: Boolean): CommitByteReservation? =
        if (isHead) {
            CommitByteReservation(this, 0L)
        } else {
            synchronized(lock) {
                if (reservedBytes >= maxBytes) {
                    null
                } else {
                    reservedBytes += followerEstimateBytes
                    CommitByteReservation(this, followerEstimateBytes)
                }
            }
        }

    /** Suspends until uncommitted bytes drop below [maxBytes] or every turn in [priorTurns] completes. */
    suspend fun awaitHeadroomOrHead(priorTurns: List<CompletableDeferred<Unit>>) {
        if (priorTurns.all { it.isCompleted }) return
        val gate: CompletableDeferred<Unit>
        synchronized(lock) {
            if (reservedBytes < maxBytes || priorTurns.all { it.isCompleted }) return
            gate = CompletableDeferred()
            waiters.addLast(gate)
        }
        val handles =
            priorTurns.filter { !it.isCompleted }.map { prior ->
                prior.invokeOnCompletion {
                    if (priorTurns.all { it.isCompleted }) gate.complete(Unit)
                }
            }
        try {
            if (priorTurns.any { !it.isCompleted }) gate.await()
        } finally {
            handles.forEach { it.dispose() }
            synchronized(lock) { waiters.remove(gate) }
        }
    }

    /** Replaces [reservation]'s held bytes with [actualBytes] and wakes followers if headroom opens. */
    fun update(
        reservation: CommitByteReservation,
        actualBytes: Long,
    ) {
        val next = actualBytes.coerceAtLeast(0L)
        val wake = mutableListOf<CompletableDeferred<Unit>>()
        synchronized(lock) {
            if (reservation.released) return
            val delta = next - reservation.bytes
            reservation.bytes = next
            reservedBytes = (reservedBytes + delta).coerceAtLeast(0L)
            if (reservedBytes < maxBytes) {
                while (waiters.isNotEmpty()) wake += waiters.removeFirst()
            }
        }
        wake.forEach { it.complete(Unit) }
    }

    /** Releases all bytes held by [reservation] and wakes paused followers when headroom opens. */
    fun release(reservation: CommitByteReservation) {
        val wake = mutableListOf<CompletableDeferred<Unit>>()
        synchronized(lock) {
            if (reservation.released) return
            reservation.released = true
            val held = reservation.bytes
            reservation.bytes = 0L
            reservedBytes = (reservedBytes - held).coerceAtLeast(0L)
            if (reservedBytes < maxBytes) {
                while (waiters.isNotEmpty()) wake += waiters.removeFirst()
            }
        }
        wake.forEach { it.complete(Unit) }
    }
}
