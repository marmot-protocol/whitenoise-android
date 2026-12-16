package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Tracks Android job runs without letting an interrupted run retire its replacement. */
internal class AttachmentDownloadJobRuns(
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private val running = mutableMapOf<Int, Job>()

    /** Registers before starting, and gives only the current live run the final handoff. */
    fun start(
        jobId: Int,
        download: suspend () -> Unit,
        onFinished: () -> Unit,
    ): Job =
        start(
            jobId = jobId,
            download = download,
            onCancelledFetch = { Unit },
            onFinished = { onFinished() },
        )

    /** Registers before starting, claiming completion under the lock and invoking [onFinished] outside it. */
    fun <T> start(
        jobId: Int,
        download: suspend () -> T,
        onCancelledFetch: () -> T,
        onFinished: (T) -> Unit,
    ): Job {
        val run =
            scope.launch(start = CoroutineStart.LAZY) {
                var outcome: T? = null
                var completed = false
                try {
                    outcome = download()
                    completed = true
                } catch (expectedCancellation: CancellationException) {
                    // A cancelled shared fetch is terminal for this transfer. Only
                    // cancellation of the Android run itself should skip jobFinished
                    // and leave retry/notification ownership with the scheduler.
                    currentCoroutineContext().ensureActive()
                }
                currentCoroutineContext().ensureActive()
                val owner = currentCoroutineContext().job
                val claimed =
                    synchronized(lock) {
                        if (running[jobId] === owner) {
                            running.remove(jobId)
                            true
                        } else {
                            false
                        }
                    }
                if (claimed) {
                    @Suppress("UNCHECKED_CAST")
                    val resolved = if (completed) outcome as T else onCancelledFetch()
                    onFinished(resolved)
                }
            }
        val previous = synchronized(lock) { running.put(jobId, run) }
        run.invokeOnCompletion { retire(jobId, run) }
        previous?.cancel()
        run.start()
        return run
    }

    /** Revokes ownership before cancellation, so delayed cleanup cannot finish a stopped job. */
    fun stop(jobId: Int): Boolean {
        val run = synchronized(lock) { running.remove(jobId) }
        run?.cancel()
        return run != null
    }

    /** A lazy cancellation or delayed old completion may remove only its own registration. */
    private fun retire(
        jobId: Int,
        run: Job,
    ) {
        synchronized(lock) {
            if (running[jobId] === run) running.remove(jobId)
        }
    }
}
