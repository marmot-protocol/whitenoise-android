package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Tracks the current credential probe and rejects results from superseded jobs. */
internal class AppLockCredentialProbe {
    private val probeGeneration = AtomicLong(0L)
    private val activeProbeJob = AtomicReference<Job?>(null)

    /** Reports whether the installed probe job is still running. */
    val isActive: Boolean
        get() = activeProbeJob.get()?.isActive == true

    /** Reserves a generation before launching a replacement probe. */
    fun nextGeneration(): Long = probeGeneration.incrementAndGet()

    /** Checks whether a probe still owns the right to apply its result. */
    fun isCurrent(generation: Long): Boolean = generation == probeGeneration.get()

    /** Invalidates the current probe generation and cancels any in-flight credential probe. */
    fun cancel() {
        probeGeneration.incrementAndGet()
        activeProbeJob.getAndSet(null)?.cancel()
    }

    /** Installs [job] as the active probe only if [generation] is still the newest probe generation. */
    fun replace(
        job: Job,
        generation: Long,
    ) {
        while (true) {
            val previous = activeProbeJob.get()
            if (!isCurrent(generation)) {
                job.cancel()
                return
            }
            if (activeProbeJob.compareAndSet(previous, job)) {
                previous?.cancel()
                return
            }
        }
    }
}
