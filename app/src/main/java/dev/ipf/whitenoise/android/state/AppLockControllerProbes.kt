package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Job

/** Invalidates the current probe generation and cancels any in-flight credential probe. */
internal fun AppLockController.cancelActiveProbe() {
    probeGeneration.incrementAndGet()
    activeProbeJob.getAndSet(null)?.cancel()
}

/** Installs [job] as the active probe only if [generation] is still the newest probe generation. */
internal fun AppLockController.replaceActiveProbe(
    job: Job,
    generation: Long,
) {
    while (true) {
        val previous = activeProbeJob.get()
        if (generation != probeGeneration.get()) {
            job.cancel()
            return
        }
        if (activeProbeJob.compareAndSet(previous, job)) {
            previous?.cancel()
            return
        }
    }
}
