package dev.ipf.whitenoise.android.state

import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks one optimistic edit attempt's unique identity and predecessor chain so pre-publish
 * cancellation can restore a live or settled predecessor without clobbering newer edits or
 * suffering from Compose `SnapshotStateMap` structural-equality elision.
 */
internal class OptimisticEditAttempt(
    val id: Long,
    var overlay: OptimisticEdit,
    val predecessor: OptimisticEditAttempt?,
    val settledPredecessorOverlay: OptimisticEdit?,
) {
    /** True once this attempt has succeeded, failed, rolled back, or cancelled after dispatch. */
    var finished: Boolean = false

    /** True only when this attempt rolled back before dispatching to the publish boundary. */
    var rolledBack: Boolean = false

    /** Outcome overlay to expose if a superseding edit later rolls back before dispatch. */
    var settledOverlay: OptimisticEdit? = null
}

/**
 * Result of rolling back an edit attempt that was cancelled before dispatching its publish call.
 */
internal data class OptimisticEditRollback(
    val targetKey: String,
    val restored: OptimisticEdit?,
    val restoredFinishedDurable: Boolean,
)

/**
 * Per-controller registry of in-flight [OptimisticEditAttempt] instances keyed by monotonic ID.
 */
internal object OptimisticEditAttempts {
    private val nextId = AtomicLong(1L)
    private val inFlightByController = WeakHashMap<ConversationController, MutableMap<Long, OptimisticEditAttempt>>()

    /** Allocates a unique attempt, installs its [OptimisticEdit] overlay, and links any live predecessor. */
    fun begin(
        controller: ConversationController,
        target: String,
        text: String,
        preEditText: String,
        durableIntent: DurablePendingEditIntent? = null,
    ): OptimisticEditAttempt {
        val id = nextId.getAndIncrement()
        val previous = controller.optimisticEdits[target]
        val predecessor =
            previous?.attemptId?.takeIf { it != 0L }?.let { previousId ->
                synchronized(inFlightByController) { inFlightByController[controller]?.get(previousId) }
            }
        // Keep the original fallback even if every intervening waiter rolls back oldest first.
        // MDK can still own a queued edit after its local admission has finished.
        val settledPredecessor =
            if (predecessor != null) {
                predecessor.settledPredecessorOverlay
            } else {
                previous?.takeIf { it.status != MessageStatus.Pending || it.durableIntent != null }
            }
        val overlay = OptimisticEdit(text, preEditText, MessageStatus.Pending, durableIntent, attemptId = id)
        val attempt = OptimisticEditAttempt(id, overlay, predecessor, settledPredecessor)
        synchronized(inFlightByController) {
            inFlightByController.getOrPut(controller) { mutableMapOf() }[id] = attempt
        }
        controller.optimisticEdits[target] = overlay
        return attempt
    }

    /** Reflects an out-of-band status projection onto a still-in-flight attempt's overlay. */
    fun updateOverlay(
        controller: ConversationController,
        updated: OptimisticEdit,
    ) {
        if (updated.attemptId == 0L) return
        synchronized(inFlightByController) {
            inFlightByController[controller]?.get(updated.attemptId)?.overlay = updated
        }
    }

    /** Marks [attempt] settled with [settledOverlay] and removes it from the in-flight table. */
    fun settle(
        controller: ConversationController,
        attempt: OptimisticEditAttempt,
        settledOverlay: OptimisticEdit?,
    ) {
        attempt.finished = true
        attempt.settledOverlay = settledOverlay
        if (settledOverlay != null) attempt.overlay = settledOverlay
        removeInFlight(controller, attempt.id)
    }

    /** Marks a post-dispatch cancelled attempt as settled with its current in-flight overlay. */
    fun markDispatchedCancelled(
        controller: ConversationController,
        attempt: OptimisticEditAttempt,
    ) {
        settle(controller, attempt, attempt.overlay)
    }

    /**
     * Rolls back [attempt] when cancelled before dispatch. Only acts if [attempt] still owns an
     * entry in [ConversationController.optimisticEdits], restoring the nearest live or settled
     * predecessor under the entry's current key (including across temporary-to-confirmed handoff).
     */
    fun rollbackBeforeDispatch(
        controller: ConversationController,
        attempt: OptimisticEditAttempt,
    ): OptimisticEditRollback? {
        attempt.finished = true
        attempt.rolledBack = true
        attempt.settledOverlay = null
        removeInFlight(controller, attempt.id)
        val currentKey =
            controller.optimisticEdits.entries
                .firstOrNull { it.value.attemptId == attempt.id }
                ?.key
                ?: return null
        val (restored, restoredFinishedDurable) = resolveFallback(attempt)
        if (restored != null) {
            controller.optimisticEdits[currentKey] = restored
        } else {
            controller.optimisticEdits.remove(currentKey)
        }
        return OptimisticEditRollback(currentKey, restored, restoredFinishedDurable)
    }

    /** Finds the nearest non-rolled-back predecessor overlay and whether it is a finished durable admission. */
    private fun resolveFallback(attempt: OptimisticEditAttempt): Pair<OptimisticEdit?, Boolean> {
        val predecessor = generateSequence(attempt.predecessor) { it.predecessor }.firstOrNull { !it.rolledBack }
        if (predecessor != null && !predecessor.finished) return predecessor.overlay to false
        // A finished predecessor can intentionally clear the overlay for an invalid edit target.
        val settled = if (predecessor == null) attempt.settledPredecessorOverlay else predecessor.settledOverlay
        val finishedDurable = settled?.durableIntent != null && settled.status == MessageStatus.Pending
        return settled to finishedDurable
    }

    /** Removes [attemptId] from the controller's in-flight table, pruning empty maps. */
    private fun removeInFlight(
        controller: ConversationController,
        attemptId: Long,
    ) {
        synchronized(inFlightByController) {
            val map = inFlightByController[controller] ?: return
            map.remove(attemptId)
            if (map.isEmpty()) inFlightByController.remove(controller)
        }
    }
}
