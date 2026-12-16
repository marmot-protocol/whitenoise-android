package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs a resource-producing native read behind a bounded handoff.
 *
 * Native work can finish after the caller's budget or lifecycle expires. The
 * producer therefore owns the resource until the handoff succeeds; a late
 * result is closed rather than leaked. The small detached scope exists only
 * until that native call returns and is necessary because cancelling an FFI
 * await cannot reliably stop work already running on Rust's blocking pool.
 */
@Suppress("TooGenericExceptionCaught") // The detached owner must capture every producer outcome for handoff or cleanup.
internal suspend fun <T> awaitBoundedInitialResourceRead(
    budgetMillis: Long,
    producerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    read: suspend () -> T,
    closeLate: suspend (T) -> Unit,
    onTimeout: () -> Nothing,
): T {
    val handoff = CompletableDeferred<Result<T>>()
    val producerScope = CoroutineScope(SupervisorJob() + producerDispatcher)
    producerScope.launch {
        // This scope is deliberately not lifecycle-cancelled: even a native
        // CancellationException is a completed producer outcome that must be
        // handed off (or have its resource closed), never an uncaught launch.
        val outcome = runCapturingThrowable(read)
        if (!handoff.complete(outcome)) {
            outcome.getOrNull()?.let { resource ->
                withContext(NonCancellable) { closeLate(resource) }
            }
        }
        producerScope.cancel()
    }

    suspend fun abandonHandoff() {
        handoff.cancel()
        // If completion won the race with cancel(), ownership transferred to
        // the handoff but the timed-out caller will not consume it. Close it
        // here; otherwise the producer observes complete()==false and closes.
        if (!handoff.isCancelled) {
            handoff.await().getOrNull()?.let { closeLate(it) }
        }
    }

    return try {
        val outcome = withTimeoutOrNull(budgetMillis.coerceAtLeast(1L)) { handoff.await() }
        if (outcome == null) {
            withContext(NonCancellable) { abandonHandoff() }
            onTimeout()
        }
        outcome.getOrThrow()
    } catch (cancel: java.util.concurrent.CancellationException) {
        withContext(NonCancellable) { abandonHandoff() }
        throw cancel
    }
}

/**
 * Owns one native snapshot producer across retry generations.
 *
 * A timed-out FFI await may still occupy a Rust blocking worker. Retrying must
 * therefore never launch a replacement while that producer is active. Once it
 * finishes, the next generation consumes the retained outcome instead of
 * repeating the native read.
 */
internal class SingleFlightBoundedInitialSnapshotRead<T>(
    private val budgetMillis: Long = INITIAL_TIMELINE_READ_BUDGET_MILLIS,
    producerDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private val producerScope = CoroutineScope(SupervisorJob() + producerDispatcher)
    private var producer: Deferred<Result<T>>? = null

    suspend fun await(read: suspend () -> T): T {
        val (current, reused) =
            synchronized(lock) {
                producer?.let { it to true }
                    ?: producerScope.asyncResult(read).also { producer = it }.let { it to false }
            }
        if (reused && current.isActive) throw ConversationInitialLoadStillInFlightException()
        return try {
            awaitProducerOutcome(current, budgetMillis).getOrThrow()
        } finally {
            if (current.isCompleted) {
                synchronized(lock) { if (producer === current) producer = null }
            }
        }
    }

    fun cancel() {
        producerScope.cancel()
    }
}

/**
 * Owns one resource-producing native read across retry generations.
 *
 * Unlike a snapshot value, a subscription must be closed if the controller is
 * cleared before a timed-out producer can hand it to a later retry. Ownership
 * remains here until exactly one caller claims the completed resource.
 */
internal class SingleFlightBoundedInitialResourceRead<T>(
    private val budgetMillis: Long = INITIAL_TIMELINE_READ_BUDGET_MILLIS,
    producerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val closeUnclaimed: suspend (T) -> Unit,
) {
    private val lock = Any()
    private val producerScope = CoroutineScope(SupervisorJob() + producerDispatcher)
    private var producer: Deferred<Result<T>>? = null
    private var cancelled = false

    suspend fun await(read: suspend () -> T): T {
        val (current, reused) = producerFor(read)
        if (reused && current.isActive) throw ConversationInitialLoadStillInFlightException()
        val outcome = awaitProducerOutcome(current, budgetMillis)
        val resource = resourceFromOutcome(current, outcome)
        claim(current)
        return resource
    }

    /** The running producer and true, or a new producer for [read] and false; throws once cancelled. */
    private fun producerFor(read: suspend () -> T): Pair<Deferred<Result<T>>, Boolean> =
        synchronized(lock) {
            if (cancelled) throw CancellationException("initial resource owner was cleared")
            producer?.let { it to true }
                ?: producerScope.asyncResult(read).also { producer = it }.let { it to false }
        }

    @Suppress("TooGenericExceptionCaught") // Result may contain any throwable raised by the native producer.
    private fun resourceFromOutcome(
        current: Deferred<Result<T>>,
        outcome: Result<T>,
    ): T =
        try {
            outcome.getOrThrow()
        } catch (throwable: Throwable) {
            clearCompletedProducer(current)
            throw throwable
        }

    private fun claim(current: Deferred<Result<T>>) {
        val claimed =
            synchronized(lock) {
                if (!cancelled && producer === current) {
                    producer = null
                    true
                } else {
                    false
                }
            }
        if (!claimed) {
            // cancel() won ownership and is responsible for closing the result.
            throw CancellationException("initial resource owner was cleared during handoff")
        }
    }

    private fun clearCompletedProducer(current: Deferred<Result<T>>) {
        if (!current.isCompleted) return
        synchronized(lock) {
            if (producer === current) producer = null
        }
    }

    fun cancel() {
        val current =
            synchronized(lock) {
                if (cancelled) return
                cancelled = true
                producer.also { producer = null }
            }
        if (current == null) {
            producerScope.cancel()
            return
        }
        producerScope.launch {
            try {
                runCatching { current.await() }
                    .getOrNull()
                    ?.getOrNull()
                    ?.let { resource ->
                        withContext(NonCancellable) {
                            runCatching { closeUnclaimed(resource) }
                        }
                    }
            } finally {
                producerScope.cancel()
            }
        }
    }
}

internal sealed class ConversationInitialLoadException(
    message: String,
) : Exception(message)

internal class ConversationInitialLoadTimeoutException :
    ConversationInitialLoadException(
        "initial conversation load exceeded its budget",
    )

internal class ConversationInitialLoadStillInFlightException :
    ConversationInitialLoadException(
        "initial conversation load is still running; restart required",
    )

/** Runs [read] and captures any throwable in the result. */
@Suppress("TooGenericExceptionCaught") // Detached producers retain every outcome.
private suspend fun <T> runCapturingThrowable(read: suspend () -> T): Result<T> =
    try {
        Result.success(read())
    } catch (throwable: Throwable) {
        Result.failure(throwable)
    }

/** Starts [read] as a producer whose outcome, success or failure, stays in its result. */
private fun <T> CoroutineScope.asyncResult(read: suspend () -> T): Deferred<Result<T>> =
    async(start = CoroutineStart.DEFAULT) {
        runCapturingThrowable(read)
    }

/** Waits up to [budgetMillis] for the producer's outcome, then throws the initial-load timeout. */
private suspend fun <T> awaitProducerOutcome(
    current: Deferred<Result<T>>,
    budgetMillis: Long,
): Result<T> =
    withTimeoutOrNull(budgetMillis.coerceAtLeast(1L)) { current.await() }
        ?: throw ConversationInitialLoadTimeoutException()

internal const val INITIAL_TIMELINE_READ_BUDGET_MILLIS = 5_000L
