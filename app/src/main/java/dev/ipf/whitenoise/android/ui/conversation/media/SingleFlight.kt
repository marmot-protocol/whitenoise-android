package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Coalesces concurrent work for the same key into one non-cancellable operation while tracking consumer ownership
 * across publication and delivery. If every caller cancels before adopting a completed result, [onAbandoned] runs
 * exactly once so ephemeral outputs cannot leak after screen exit while active sibling waiters stay intact.
 */
internal class SingleFlight<K, V> {
    private class Flight<V> {
        val deferred = CompletableDeferred<V>()
        var unsettledCallers = 0
        var adoptedCallers = 0
        var completed = false
        var result: V? = null
    }

    private val lock = Any()
    private val inFlight = mutableMapOf<K, Flight<V>>()

    @VisibleForTesting
    @Volatile
    internal var onWaiterJoinedForTests: ((K, Int) -> Unit)? = null

    /**
     * Joins or starts the flight for [key], invoking [onAbandoned] if all callers cancel before adopting the result.
     */
    suspend fun run(
        key: K,
        onAbandoned: (V) -> Unit = {},
        block: suspend () -> V,
    ): V {
        currentCoroutineContext().ensureActive()
        val (flight, owner) = joinFlight(key)
        var settled = false
        val settle: (Boolean) -> Unit = { adopted ->
            if (!settled) {
                settled = true
                settleCaller(flight, adopted, onAbandoned)
            }
        }
        return if (!owner) {
            awaitFlight(flight, settle)
        } else {
            executeFlight(key, flight, block, settle)
        }
    }

    /** Registers a caller on an active flight for [key] or starts a new flight as owner. */
    private fun joinFlight(key: K): Pair<Flight<V>, Boolean> {
        val (target, owner, count) =
            synchronized(lock) {
                val existing = inFlight[key]?.takeIf { !it.completed && it.deferred.isActive }
                val isOwner = existing == null
                val flight = existing ?: Flight<V>().also { inFlight[key] = it }
                flight.unsettledCallers++
                Triple(flight, isOwner, flight.unsettledCallers)
            }
        if (!owner) onWaiterJoinedForTests?.invoke(key, count)
        return target to owner
    }

    /** Suspends a coalesced waiter until [flight] finishes and settles adoption on exit. */
    private suspend fun awaitFlight(
        flight: Flight<V>,
        settle: (Boolean) -> Unit,
    ): V =
        try {
            val value = flight.deferred.await()
            currentCoroutineContext().ensureActive()
            settle(true)
            value
        } finally {
            settle(false)
        }

    /**
     * Executes [block] non-cancellably for [flight], publishing or failing all waiters. The flight only fetches a file
     * into the app, so retiring an account does not wait for a Save that is held here.
     */
    @Suppress("SuspendFunSwallowedCancellation") // Notifies waiting callers of failure before rethrowing cancellation.
    private suspend fun executeFlight(
        key: K,
        flight: Flight<V>,
        block: suspend () -> V,
        settle: (Boolean) -> Unit,
    ): V =
        try {
            val value =
                AttachmentSaveSettlement.fetching {
                    withContext(NonCancellable) {
                        val produced = block()
                        synchronized(lock) {
                            flight.result = produced
                            flight.completed = true
                            if (inFlight[key] === flight) inFlight.remove(key)
                        }
                        flight.deferred.complete(produced)
                        produced
                    }
                }
            currentCoroutineContext().ensureActive()
            settle(true)
            value
        } catch (cancelled: CancellationException) {
            failFlightIfIncomplete(key, flight, cancelled)
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") throwable: Throwable,
        ) {
            failFlightIfIncomplete(key, flight, throwable)
            throw throwable
        } finally {
            settle(false)
        }

    /** Completes [flight] exceptionally and removes it from [inFlight] if not yet completed. */
    private fun failFlightIfIncomplete(
        key: K,
        flight: Flight<V>,
        throwable: Throwable,
    ) {
        val shouldFail =
            synchronized(lock) {
                if (inFlight[key] === flight) inFlight.remove(key)
                !flight.completed
            }
        if (shouldFail) flight.deferred.completeExceptionally(throwable)
    }

    /** Records one caller's outcome and invokes [onAbandoned] when all callers cancel unadopted. */
    private fun settleCaller(
        flight: Flight<V>,
        adopted: Boolean,
        onAbandoned: (V) -> Unit,
    ) {
        var abandoned: V? = null
        var hasAbandoned = false
        synchronized(lock) {
            flight.unsettledCallers--
            if (adopted) flight.adoptedCallers++
            if (flight.completed && flight.unsettledCallers == 0 && flight.adoptedCallers == 0) {
                abandoned = flight.result
                hasAbandoned = true
            }
        }
        if (hasAbandoned) {
            @Suppress("UNCHECKED_CAST")
            onAbandoned(abandoned as V)
        }
    }
}

/** Result of one ephemeral playback single-flight, distinguishing a fresh publication from a reused live file. */
internal data class EphemeralMaterializationResult(
    val file: java.io.File,
    val newlyPublished: Boolean,
)
