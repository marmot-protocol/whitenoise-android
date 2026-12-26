package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Maximum idle wait for one untrusted ContentResolver read during attachment preparation. */
internal const val DEFAULT_PROVIDER_READ_TIMEOUT_MS: Long = 15_000L

/**
 * How many idle limits the composer waits for a pick's open and first byte. Some cloud providers download the whole
 * file inside `openDocument` and deliver nothing until it is done, so only a stream that stops after it has started
 * is held to the idle limit. Removing the pick frees Send at once, so the longer wait never locks it.
 */
internal const val PROVIDER_FIRST_BYTE_TIMEOUT_MULTIPLIER: Long = 8L

private const val MAX_PROVIDER_READ_THREADS = 24
private const val PROVIDER_ABORT_THREADS = 4
private const val PROVIDER_ABORT_QUEUE_CAPACITY = 32
private const val LOCAL_CLEANUP_THREADS = 4
private const val WORKER_KEEP_ALIVE_SECONDS = 30L
private const val MAX_TOTAL_TIMEOUT_MULTIPLIER = 60L

/**
 * How many idle limits a read that was given the longer first-byte wait may take in all. At the default idle limit
 * this is two hours, in which the largest attachment, 512 MiB, arrives at 0.6 Mbit/s. There is still an end, because a
 * provider that sends one byte just inside every idle limit would otherwise keep a worker slot for good.
 */
private const val PATIENT_TOTAL_TIMEOUT_MULTIPLIER = 480L

@Suppress("MissingUseCall") // Process-wide daemon pool; idle worker threads auto-retire after keep-alive.
private val providerIoExecutor =
    ThreadPoolExecutor(
        0,
        MAX_PROVIDER_READ_THREADS,
        WORKER_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        daemonThreadFactory("wn-provider-read"),
    )

// Dedicated pool for untrusted provider abort RPCs (stream close, CancellationSignal cancel) so a wedged
// provider close can never block callers, the watchdog timer, or trusted local app cleanup.
@Suppress("MissingUseCall") // Process-wide daemon pool with core thread timeout; idle threads auto-retire.
private val providerAbortExecutor =
    ThreadPoolExecutor(
        PROVIDER_ABORT_THREADS,
        PROVIDER_ABORT_THREADS,
        WORKER_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(PROVIDER_ABORT_QUEUE_CAPACITY),
        daemonThreadFactory("wn-provider-abort"),
        ThreadPoolExecutor.DiscardOldestPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

// Dedicated pool for trusted local app cleanup (deleting temp upload snapshots, releasing editor leases).
// corePoolSize == maxPoolSize with core timeout so LinkedBlockingQueue never bottlenecks at a single thread.
@Suppress("MissingUseCall") // Process-wide daemon pool with core thread timeout; idle threads auto-retire.
private val localCleanupExecutor =
    ThreadPoolExecutor(
        LOCAL_CLEANUP_THREADS,
        LOCAL_CLEANUP_THREADS,
        WORKER_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        daemonThreadFactory("wn-local-cleanup"),
    ).apply { allowCoreThreadTimeOut(true) }

private val providerWatchdogExecutor: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor(daemonThreadFactory("wn-provider-watchdog"))

/** Result of one bounded untrusted provider read. */
internal sealed interface ProviderReadResult<out T> {
    /** Provider finished before its stall or total deadline. */
    data class Completed<out T>(
        val value: T,
    ) : ProviderReadResult<T>

    /** Provider made no progress before its stall or total deadline. */
    data object TimedOut : ProviderReadResult<Nothing>

    /** Worker pool or per-authority cap was saturated by wedged reads; retryable and not proof of an unreadable URI. */
    data object Saturated : ProviderReadResult<Nothing>
}

/** Tracks open streams, cancellation signals, partial temp files, progress ticks, and the worker thread. */
@Suppress("TooManyFunctions") // Cohesive abort/progress handle for one detached provider read worker.
internal class ProviderReadHandle(
    private val onAbort: () -> Unit = {},
) {
    private val lock = Any()

    @Volatile private var abortedFlag = false
    private val lastProgress = AtomicLong(System.nanoTime())

    @Volatile private var awaitingFirstByte = false
    private var runningThread: Thread? = null
    private var interruptedByAbort = false
    private val closeables = mutableListOf<AutoCloseable>()
    private val signals = mutableListOf<CancellationSignal>()
    private val tempFiles = mutableListOf<File>()

    /** True once the read timed out or its caller cancelled. */
    val isAborted: Boolean
        get() = abortedFlag

    /** Throws [CancellationException] if the read has already timed out or been cancelled. */
    fun checkActive() {
        if (abortedFlag) throw CancellationException("Provider read aborted")
    }

    /** Extends the idle stall watchdog when a large provider stream makes forward progress. */
    fun touchProgress() {
        lastProgress.set(System.nanoTime())
    }

    /** Starts an open, which may wait the first-byte limit until [markByteRead] reports the stream's first byte. */
    internal fun beginOpen() {
        lastProgress.set(System.nanoTime())
        awaitingFirstByte = true
    }

    /** Records bytes from the provider, ending any first-byte wait so a later stall is held to the idle limit. */
    internal fun markByteRead() {
        lastProgress.set(System.nanoTime())
        awaitingFirstByte = false
    }

    /** Whether an open began and its stream has not yet delivered a byte. */
    internal fun isAwaitingFirstByte(): Boolean = awaitingFirstByte

    /** Timestamp of the most recent forward-progress signal in [System.nanoTime] units. */
    internal fun lastProgressNanos(): Long = lastProgress.get()

    /** Registers an open provider stream or descriptor so abort closes it on the untrusted abort pool. */
    fun registerCloseable(closeable: AutoCloseable?) {
        if (closeable == null) return
        val closeNow =
            synchronized(lock) {
                if (abortedFlag) {
                    true
                } else {
                    closeables += closeable
                    false
                }
            }
        if (closeNow) dispatchProviderAbort { closeable.close() }
    }

    /** Registers an Android [CancellationSignal] so abort cancels it on the untrusted abort pool. */
    fun registerSignal(signal: CancellationSignal?) {
        if (signal == null) return
        val cancelNow =
            synchronized(lock) {
                if (abortedFlag) {
                    true
                } else {
                    signals += signal
                    false
                }
            }
        if (cancelNow) dispatchProviderAbort { signal.cancel() }
    }

    /** Registers a partial local temp file so abort deletes it immediately even if the worker stays wedged. */
    fun registerTempFile(file: File) {
        val deleteNow =
            synchronized(lock) {
                if (abortedFlag) {
                    true
                } else {
                    tempFiles += file
                    false
                }
            }
        if (deleteNow) dispatchProviderCleanup { Files.deleteIfExists(file.toPath()) }
    }

    /** Removes a temp file from abort cleanup once the caller adopted or already deleted it. */
    fun unregisterTempFile(file: File) {
        synchronized(lock) { tempFiles -= file }
    }

    /** Binds the currently executing worker thread so abort can interrupt blocking waits. */
    internal fun bindThread(thread: Thread) {
        synchronized(lock) {
            runningThread = thread
            if (abortedFlag) {
                interruptedByAbort = true
                thread.interrupt()
            }
        }
    }

    /** Detaches the worker thread and reports whether abort delivered an interrupt to clear. */
    internal fun unbindThread(): Boolean =
        synchronized(lock) {
            runningThread = null
            interruptedByAbort
        }

    /** Marks the read aborted, interrupts its worker thread, and dispatches provider and temp-file cleanups. */
    internal fun abort() {
        var pendingCloseables: List<AutoCloseable> = emptyList()
        var pendingSignals: List<CancellationSignal> = emptyList()
        var pendingTempFiles: List<File> = emptyList()
        synchronized(lock) {
            if (abortedFlag) return
            abortedFlag = true
            pendingCloseables = closeables.toList()
            pendingSignals = signals.toList()
            pendingTempFiles = tempFiles.toList()
            closeables.clear()
            signals.clear()
            tempFiles.clear()
            runningThread?.let { thread ->
                interruptedByAbort = true
                thread.interrupt()
            }
        }
        onAbort()
        pendingSignals.forEach { signal -> dispatchProviderAbort { signal.cancel() } }
        pendingCloseables.forEach { closeable -> dispatchProviderAbort { closeable.close() } }
        pendingTempFiles.forEach { file -> dispatchProviderCleanup { Files.deleteIfExists(file.toPath()) } }
    }

    companion object {
        private val active = ThreadLocal<ProviderReadHandle?>()

        /** Returns the active [ProviderReadHandle] bound to the current worker thread, if any. */
        internal fun current(): ProviderReadHandle? = active.get()

        /** Binds [handle] for the duration of a worker execution on the current thread. */
        internal fun setCurrent(handle: ProviderReadHandle?) {
            if (handle == null) active.remove() else active.set(handle)
        }
    }
}

private class DeliveryBox<T>(
    value: T,
) {
    val value: T = value
}

private val HANDOFF_CLAIMED = Any()
private val HANDOFF_CLOSED = Any()

/**
 * Wraps an open provider [InputStream] so every chunk read extends the stall watchdog and checks abort status,
 * while registering the stream with [handle] for immediate abort closure.
 */
internal fun InputStream.trackingProviderRead(handle: ProviderReadHandle): InputStream {
    handle.registerCloseable(this)
    return object : FilterInputStream(this) {
        override fun read(): Int {
            handle.checkActive()
            val byte = super.read()
            if (byte >= 0) handle.markByteRead()
            return byte
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            handle.checkActive()
            val count = super.read(b, off, len)
            if (count > 0) handle.markByteRead()
            return count
        }
    }
}

/**
 * Opens [uri] with a registered [CancellationSignal] and wraps its stream for progress and abort tracking.
 * Falls back to `openInputStream` only when `openAssetFileDescriptor` returns null or throws
 * [UnsupportedOperationException] (never retrying after `FileNotFoundException`, `SecurityException`, or abort).
 */
@Suppress("MissingUseCall") // Factory returning InputStream for caller's use; afd closes on createInputStream error.
internal fun ContentResolver.openBoundedInputStream(
    uri: Uri,
    handle: ProviderReadHandle? = ProviderReadHandle.current(),
): InputStream? =
    if (handle == null) {
        openInputStream(uri)
    } else {
        handle.checkActive()
        val afd =
            if (Build.FINGERPRINT == "robolectric") {
                // Robolectric's ShadowContentResolver serves registerInputStreamSupplier only from openInputStream.
                runCatching { openBoundedAssetFileDescriptor(uri, handle) }
                    .onFailure { failure ->
                        if (failure is CancellationException) throw failure
                        handle.checkActive()
                    }.getOrNull()
            } else {
                try {
                    openBoundedAssetFileDescriptor(uri, handle)
                } catch (_: UnsupportedOperationException) {
                    handle.checkActive()
                    null
                }
            }
        val stream =
            if (afd != null) {
                var opened: InputStream? = null
                try {
                    afd.createInputStream().also { opened = it }
                } finally {
                    if (opened == null) runCatching { afd.close() }
                }
            } else {
                handle.beginOpen()
                openInputStream(uri)
            }
        stream?.trackingProviderRead(handle)
    }

/** Opens a read-only [AssetFileDescriptor] for [uri] wired to a registered [CancellationSignal] and abort handle. */
@Suppress("MissingUseCall") // Factory returning AssetFileDescriptor for caller's use; handle closes on abort.
internal fun ContentResolver.openBoundedAssetFileDescriptor(
    uri: Uri,
    handle: ProviderReadHandle,
): AssetFileDescriptor? {
    handle.checkActive()
    val signal = CancellationSignal().also(handle::registerSignal)
    handle.beginOpen()
    return openAssetFileDescriptor(uri, "r", signal)?.also { afd ->
        handle.registerCloseable(afd)
        handle.touchProgress()
    }
}

/** Queries [OpenableColumns.SIZE] for [uri] with a registered [CancellationSignal], returning -1 when unavailable. */
internal fun ContentResolver.queryBoundedContentSize(
    uri: Uri,
    handle: ProviderReadHandle? = ProviderReadHandle.current(),
): Long {
    if (handle == null) return queryContentSize(this, uri)
    handle.checkActive()
    val signal = CancellationSignal().also(handle::registerSignal)
    var size = -1L
    runCatching {
        query(uri, arrayOf(OpenableColumns.SIZE), null, null, null, signal)?.use { cursor ->
            handle.registerCloseable(cursor)
            if (cursor.moveToFirst() && !cursor.isNull(0)) {
                size = cursor.getLong(0)
            }
        }
    }
    return size
}

/**
 * Runs a blocking untrusted provider read on a detached daemon worker guarded by a real-time stall watchdog.
 *
 * Returns [ProviderReadResult.TimedOut] on stall/deadline, [ProviderReadResult.Saturated] when per-authority or global
 * worker limits are exhausted by wedged reads, or cancels immediately when the caller cancels. Any value produced after
 * abandonment is passed to [onAbandoned] on the isolated local-cleanup pool so temp files never leak.
 */
@Suppress("LongParameterList") // Timeout bounds, optional authority quota, late cleanup hook, and worker block.
internal suspend fun <T> runBoundedProviderRead(
    timeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    firstByteTimeoutMs: Long = timeoutMs,
    maxTotalMs: Long =
        timeoutMs *
            if (firstByteTimeoutMs > timeoutMs) PATIENT_TOTAL_TIMEOUT_MULTIPLIER else MAX_TOTAL_TIMEOUT_MULTIPLIER,
    authority: String? = null,
    onAbandoned: (T) -> Unit = {},
    block: (ProviderReadHandle) -> T,
): ProviderReadResult<T> {
    require(timeoutMs > 0L) { "timeoutMs must be positive" }
    val startedAtNanos = System.nanoTime()
    val permit =
        ProviderWorkerBudget.acquire(authority, timeoutMs, providerWatchdogExecutor)
            ?: return ProviderReadResult.Saturated
    val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)
    val remainingTotalMs = (maxTotalMs.coerceAtLeast(timeoutMs) - waitedMs).coerceAtLeast(1L)
    val idleTimeoutMs = minOf(timeoutMs, remainingTotalMs)
    val firstByteLeftMs = (firstByteTimeoutMs - waitedMs).coerceAtLeast(timeoutMs)
    val limits = WatchdogLimits(idleTimeoutMs, minOf(firstByteLeftMs, remainingTotalMs))
    val handoff = AtomicReference<Any?>(null)
    return try {
        val result = awaitBoundedProviderRead(limits, remainingTotalMs, permit, handoff, onAbandoned, block)
        handoff.set(HANDOFF_CLAIMED)
        result
    } finally {
        val late = handoff.getAndSet(HANDOFF_CLOSED)
        if (late is DeliveryBox<*>) {
            @Suppress("UNCHECKED_CAST")
            dispatchProviderCleanup { onAbandoned((late as DeliveryBox<T>).value) }
        }
    }
}

/** Bridges one detached worker and its real-time watchdog to a cancellable coroutine continuation. */
@Suppress("LongParameterList") // Internal coroutine bridge sharing settlement and authority permit state.
private suspend fun <T> awaitBoundedProviderRead(
    limits: WatchdogLimits,
    maxTotalMs: Long,
    permit: WorkerPermit,
    handoff: AtomicReference<Any?>,
    onAbandoned: (T) -> Unit,
    block: (ProviderReadHandle) -> T,
): ProviderReadResult<T> =
    suspendCancellableCoroutine { continuation ->
        val settled = AtomicBoolean(false)
        val handle = ProviderReadHandle { ProviderWorkerBudget.markAbandoned(permit) }
        val hardDeadlineNanos =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxTotalMs.coerceAtLeast(limits.idleMs))
        val timerRef = AtomicReference<ScheduledFuture<*>?>(null)
        scheduleProviderWatchdog(limits, hardDeadlineNanos, settled, handle, timerRef, continuation)
        continuation.invokeOnCancellation {
            timerRef.getAndSet(null)?.cancel(false)
            if (settled.compareAndSet(false, true)) handle.abort()
        }
        try {
            providerIoExecutor.execute {
                executeProviderRead(permit, settled, handle, timerRef, handoff, onAbandoned, block, continuation)
            }
        } catch (_: RejectedExecutionException) {
            ProviderWorkerBudget.release(permit)
            timerRef.getAndSet(null)?.cancel(false)
            if (settled.compareAndSet(false, true)) {
                handle.abort()
                continuation.resume(ProviderReadResult.Saturated)
            }
        }
    }

/** Reschedules a real-time watchdog while streaming makes progress, or times out when stalled. */
@Suppress("LongParameterList") // Internal watchdog loop sharing one atomic settlement state.
private fun <T> scheduleProviderWatchdog(
    limits: WatchdogLimits,
    hardDeadlineNanos: Long,
    settled: AtomicBoolean,
    handle: ProviderReadHandle,
    timerRef: AtomicReference<ScheduledFuture<*>?>,
    continuation: CancellableContinuation<ProviderReadResult<T>>,
) {
    if (settled.get()) return
    val now = System.nanoTime()
    val idleRemaining = limits.idleNanos(handle.isAwaitingFirstByte()) - (now - handle.lastProgressNanos())
    val totalRemaining = hardDeadlineNanos - now
    // Wakes at least once per idle limit, so a stream that starts during a first-byte wait is held to it promptly.
    val nextDelay = minOf(idleRemaining, totalRemaining, limits.idleNanos(waiting = false))
    if (nextDelay <= 0L) {
        timerRef.set(null)
        if (settled.compareAndSet(false, true)) {
            handle.abort()
            continuation.resume(ProviderReadResult.TimedOut)
        }
    } else {
        val scheduled =
            providerWatchdogExecutor.schedule(
                {
                    scheduleProviderWatchdog(
                        limits,
                        hardDeadlineNanos,
                        settled,
                        handle,
                        timerRef,
                        continuation,
                    )
                },
                nextDelay,
                TimeUnit.NANOSECONDS,
            )
        timerRef.getAndSet(scheduled)?.cancel(false)
        if (settled.get()) timerRef.getAndSet(null)?.cancel(false)
    }
}

/** The idle limit for a started stream, [idleMs], and the longer wait for the open and first byte, [firstByteMs]. */
private class WatchdogLimits(
    val idleMs: Long,
    val firstByteMs: Long,
) {
    /** The idle limit in nanoseconds, or the longer first-byte wait while [waiting] for a first byte. */
    fun idleNanos(waiting: Boolean): Long = TimeUnit.MILLISECONDS.toNanos(if (waiting) firstByteMs else idleMs)
}

/** Runs [block] on a worker thread, settling [continuation] once or cleaning up late results via [onAbandoned]. */
@Suppress("LongParameterList", "TooGenericExceptionCaught") // Worker throwables must settle or stay post-abort.
private fun <T> executeProviderRead(
    permit: WorkerPermit,
    settled: AtomicBoolean,
    handle: ProviderReadHandle,
    timerRef: AtomicReference<ScheduledFuture<*>?>,
    handoff: AtomicReference<Any?>,
    onAbandoned: (T) -> Unit,
    block: (ProviderReadHandle) -> T,
    continuation: CancellableContinuation<ProviderReadResult<T>>,
) {
    try {
        if (settled.get() || handle.isAborted) return
        handle.bindThread(Thread.currentThread())
        ProviderReadHandle.setCurrent(handle)
        try {
            val value = block(handle)
            timerRef.getAndSet(null)?.cancel(false)
            if (settled.compareAndSet(false, true) && handoff.compareAndSet(null, DeliveryBox(value))) {
                continuation.resume(ProviderReadResult.Completed(value))
            } else {
                dispatchProviderCleanup { onAbandoned(value) }
            }
        } catch (failure: Throwable) {
            timerRef.getAndSet(null)?.cancel(false)
            if (settled.compareAndSet(false, true)) continuation.resumeWithException(failure)
        } finally {
            timerRef.getAndSet(null)?.cancel(false)
            ProviderReadHandle.setCurrent(null)
            if (handle.unbindThread()) Thread.interrupted()
        }
    } finally {
        ProviderWorkerBudget.release(permit)
    }
}

/** Dispatches an untrusted provider abort RPC onto a dedicated multi-thread daemon pool. */
private fun dispatchProviderAbort(action: () -> Unit) {
    providerAbortExecutor.execute { runCatching(action) }
}

/** Runs trusted local app cleanup (file deletes, lease releases) on a pool isolated from provider IPC. */
internal fun dispatchProviderCleanup(action: () -> Unit) {
    localCleanupExecutor.execute { runCatching(action) }
}

/** Builds named daemon threads so provider worker pools never keep the process alive. */
private fun daemonThreadFactory(prefix: String): ThreadFactory {
    val sequence = AtomicInteger(1)
    return ThreadFactory { runnable ->
        Thread(runnable, "$prefix-${sequence.getAndIncrement()}").apply { isDaemon = true }
    }
}
