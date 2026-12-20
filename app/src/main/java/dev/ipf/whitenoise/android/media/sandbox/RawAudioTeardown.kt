package dev.ipf.whitenoise.android.media.sandbox

import android.os.Looper
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated off-main single-thread executors for raw audio retirement:
 * - [audioControlExecutor] runs only fast hardware `AudioTrack.pause()`/`close()` calls so buffered
 *   audio silences immediately without queuing behind slow isolated-stream or file cleanup.
 * - [cleanupExecutor] runs isolated stream closure and ephemeral voice-draft file deletion off Main.
 */
internal object RawAudioTeardown {
    val audioControlExecutor: Executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "raw-audio-control").apply { isDaemon = true }
        }

    val cleanupExecutor: Executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "raw-audio-cleanup").apply { isDaemon = true }
        }

    private val lastAudioControlTeardown = AtomicReference<Future<*>?>(null)

    /** Submits a hardware teardown task onto [audioControlExecutor] and records it as the FIFO tail fence. */
    internal fun submitAudioControl(task: FutureTask<Unit>) {
        synchronized(this) {
            lastAudioControlTeardown.set(task)
            audioControlExecutor.execute(task)
        }
    }

    /** Awaits the latest hardware teardown submitted to [audioControlExecutor] across all render sessions. */
    internal fun awaitPendingControl() {
        awaitFutureQuietly(lastAudioControlTeardown.get())
    }

    /** Runs [action] on [executor] when called on the Main thread, otherwise inline. */
    fun runOffMainIfMain(
        executor: Executor = cleanupExecutor,
        action: () -> Unit,
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            executor.execute(action)
        } else {
            action()
        }
    }
}

/** Creates a cancellable-free [FutureTask] that silences and releases a hardware [sink] off Main. */
internal fun hardwarePcmTeardownTask(
    sink: RawPcmSink,
    pauseFirst: Boolean,
): FutureTask<Unit> =
    FutureTask(
        {
            if (pauseFirst) runCatching { sink.pause() }
            runCatching { sink.close() }
        },
        Unit,
    )

/**
 * Awaits a retiring hardware [AudioTrack] teardown off Main before starting replacement output so
 * buffered pre-seek or previous-source audio cannot overlap the new playback output.
 */
internal fun awaitPendingPcmTeardown(
    pending: Future<*>?,
    audioControlExecutor: Executor? = null,
) {
    awaitFutureQuietly(pending)
    if (audioControlExecutor === RawAudioTeardown.audioControlExecutor) {
        RawAudioTeardown.awaitPendingControl()
    }
}

/** Joins [pending] off Main, restoring interrupt status and absorbing already-handled sink errors. */
private fun awaitFutureQuietly(pending: Future<*>?) {
    if (pending == null || pending.isDone) return
    try {
        pending.get()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } catch (_: ExecutionException) {
        // Best-effort retirement barrier; sink errors are already absorbed on the control thread.
    }
}

/**
 * Tears down an already-detached [sink]. Hardware-backed sinks (`offMainTeardown == true`) dispatch
 * their pre-registered [hardwareTask] onto [audioControlExecutor] so AudioTrack binder calls never
 * block Main; deterministic in-memory test sinks run synchronously and surface pause refusal directly.
 */
@Suppress("TooGenericExceptionCaught") // Retirement closes the exact sink even when pause fails.
internal fun teardownPcmSink(
    sink: RawPcmSink?,
    pauseFirst: Boolean,
    audioControlExecutor: Executor,
    hardwareTask: FutureTask<Unit>? = null,
): RawOutputFailure? =
    when {
        sink == null -> null
        sink.offMainTeardown -> {
            val task = hardwareTask ?: hardwarePcmTeardownTask(sink, pauseFirst)
            if (audioControlExecutor === RawAudioTeardown.audioControlExecutor) {
                RawAudioTeardown.submitAudioControl(task)
            } else {
                audioControlExecutor.execute(task)
            }
            null
        }
        !pauseFirst ->
            try {
                sink.close()
                null
            } catch (failure: Exception) {
                RawOutputFailure("Raw audio seek refused", failure)
            }
        else ->
            try {
                sink.pause()
                null
            } catch (failure: Exception) {
                RawOutputFailure("Raw audio pause refused", failure)
            } finally {
                runCatching { sink.close() }
            }
    }

/** Closes detached isolated streams off Main on [cleanupExecutor] when invoked from the UI thread. */
internal fun closeStreamsOffMainIfMain(
    retired: RawAvStream?,
    active: RawAvStream?,
    cleanupExecutor: Executor,
) {
    if (retired == null && active == null) return
    RawAudioTeardown.runOffMainIfMain(cleanupExecutor) {
        retired?.close()
        active?.close()
    }
}
