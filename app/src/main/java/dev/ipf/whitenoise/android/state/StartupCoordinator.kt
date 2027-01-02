package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Keeps one process-owned bootstrap attempt alive across UI timeout/retry cycles. */
internal class BootstrapAttemptCoordinator {
    private val lock = Mutex()
    private var attempt: Deferred<Unit>? = null

    suspend fun currentOrStart(start: () -> Deferred<Unit>): Deferred<Unit> =
        lock.withLock {
            attempt?.takeIf { it.isActive } ?: start().also { attempt = it }
        }
}

/**
 * Owns one live Marmot runtime and terminally closes failed instances before replacement.
 *
 * Construction and configuration run back to back in one hop to [nativeContext], and only start and failure cleanup
 * run in the caller's context. Bootstrap starts on the main thread while the first composition is still being produced,
 * so a hop back to the caller between the two native stages would queue configuration behind that composition.
 */
internal class BootstrapRuntimeCoordinator<T : Any>(
    private val nativeContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val lock = Mutex()
    private var runtime: T? = null
    private var started = false
    private var finished = false
    private var initializationFailure: Throwable? = null

    /**
     * Returns the runtime with its start under way, constructing and configuring it in [nativeContext] and then
     * calling [start] in the caller's context; [finish] waits for the outcome. A failure after construction closes
     * that runtime, and a failed close blocks every later open.
     */
    @Suppress("TooGenericExceptionCaught") // Startup and cleanup failures must leave the runtime in a safe state.
    suspend fun open(
        construct: suspend () -> T,
        configure: suspend (T) -> Unit,
        start: suspend (T) -> Unit,
        closeAfterFailure: suspend (T) -> Unit,
    ): T =
        lock.withLock {
            initializationFailure?.let { throw it }
            runtime?.takeIf { started }?.let { return@withLock it }
            var opened: T? = runtime
            try {
                withContext(nativeContext) {
                    val constructed = opened ?: construct().also { runtime = it }
                    opened = constructed
                    configure(constructed)
                }
                val configured = checkNotNull(opened)
                start(configured)
                started = true
                configured
            } catch (failure: Throwable) {
                // A construction failure leaves nothing to close.
                opened?.let { closeFailed(it, failure, closeAfterFailure) }
                throw failure
            }
        }

    /** Runs [complete] once for the runtime [open] returned, closing that runtime when it fails. */
    @Suppress("TooGenericExceptionCaught") // As in [open]: any failed start must leave the runtime closed.
    suspend fun finish(
        complete: suspend (T) -> Unit,
        closeAfterFailure: suspend (T) -> Unit,
    ) = lock.withLock {
        val opened = runtime?.takeIf { started && !finished } ?: return@withLock
        try {
            complete(opened)
            finished = true
        } catch (failure: Throwable) {
            closeFailed(opened, failure, closeAfterFailure)
            throw failure
        }
    }

    /** Closes [failed] even when the caller was cancelled, so a retry can open a new runtime. */
    @Suppress("TooGenericExceptionCaught") // A failed close is kept as the reason no later open may proceed.
    private suspend fun closeFailed(
        failed: T,
        failure: Throwable,
        closeAfterFailure: suspend (T) -> Unit,
    ) {
        var closed = false
        try {
            withContext(NonCancellable) { closeAfterFailure(failed) }
            closed = true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        } finally {
            if (closed) {
                runtime = null
                started = false
            } else {
                initializationFailure = failure
            }
        }
    }
}
