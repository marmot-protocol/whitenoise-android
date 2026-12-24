package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** Per-key availability signal waiters owned under [AttachmentTransferCoordinator]'s lock. */
internal class AttachmentAvailabilitySignals {
    private val waiters = mutableMapOf<String, MutableSet<CompletableDeferred<Unit>>>()
    private val lastCacheAvailability = mutableMapOf<String, Boolean>()

    /** Registers a new waiter completed the next time [key] transitions to locally available. */
    fun register(key: String): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { waiter ->
            waiters.getOrPut(key, ::mutableSetOf).add(waiter)
        }

    /** Removes a previously registered [waiter] for [key]. */
    fun unregister(
        key: String,
        waiter: CompletableDeferred<Unit>,
    ) {
        waiters[key]?.let { registered ->
            registered.remove(waiter)
            if (registered.isEmpty()) {
                waiters.remove(key)
            }
        }
    }

    /** True while at least one caller is suspended waiting for [key]'s next availability transition. */
    fun hasWaiters(key: String): Boolean = waiters[key].isNullOrEmpty().not()

    /** Records a cache-refresh outcome and wakes waiters on a fresh transition to available. */
    fun onRefresh(
        key: String,
        available: Boolean?,
    ) {
        val previous = lastCacheAvailability[key]
        if (available != null) {
            lastCacheAvailability[key] = available
        }
        if (available == true && previous != true) {
            completeWaiters(key)
        }
    }

    /** Records a terminal transfer state and wakes waiters when [state] is [AttachmentTransferState.Available]. */
    fun onTerminal(
        key: String,
        state: AttachmentTransferState,
    ) {
        when (state) {
            AttachmentTransferState.Available -> {
                lastCacheAvailability[key] = true
                completeWaiters(key)
            }
            AttachmentTransferState.NotRetained -> lastCacheAvailability[key] = false
            else -> Unit
        }
    }

    /** Cancels and discards all waiters and remembered cache state for retired [key]. */
    fun retire(key: String) {
        waiters.remove(key)?.forEach { it.cancel() }
        lastCacheAvailability.remove(key)
    }

    /** Completes and removes all pending availability waiters for [key]. */
    private fun completeWaiters(key: String) {
        waiters.remove(key)?.forEach { it.complete(Unit) }
    }
}

/** Runs a cache-refresh availability probe, converting non-cancellation errors to null. */
internal suspend fun probeForRefresh(probe: suspend () -> Boolean): Boolean? =
    try {
        probe()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }

/** Resolves the terminal transfer state after a cancellation from [stateBeforeDownload]. */
internal fun cancellationTerminalState(stateBeforeDownload: AttachmentTransferState): AttachmentTransferState =
    if (stateBeforeDownload == AttachmentTransferState.Available) {
        AttachmentTransferState.Available
    } else {
        AttachmentTransferState.Remote
    }

/** The state after an availability probe: a verified body wins, and a settled outcome stays until the user acts. */
internal fun refreshedState(
    previous: AttachmentTransferState,
    available: Boolean?,
): AttachmentTransferState =
    when {
        // A verified cache publication that won the cancel race is still the
        // truthful answer, and marmot-protocol/whitenoise-android#2045 allows it.
        available == true -> AttachmentTransferState.Available
        available == null && previous == AttachmentTransferState.Resolving -> AttachmentTransferState.Remote
        available == null -> previous
        // Loss of a previously displayed body is not a new automatic-download demand.
        previous == AttachmentTransferState.Available -> AttachmentTransferState.NotRetained
        previous == AttachmentTransferState.NotRetained -> AttachmentTransferState.NotRetained
        previous == AttachmentTransferState.Failed -> AttachmentTransferState.Failed
        previous == AttachmentTransferState.StorageBlocked -> AttachmentTransferState.StorageBlocked
        previous == AttachmentTransferState.Cancelled -> AttachmentTransferState.Cancelled
        else -> AttachmentTransferState.Remote
    }

/** Maps verified post-load retention to Available or NotRetained. */
internal fun attachmentStateAfterRetention(retained: Boolean): AttachmentTransferState =
    if (retained) AttachmentTransferState.Available else AttachmentTransferState.NotRetained
