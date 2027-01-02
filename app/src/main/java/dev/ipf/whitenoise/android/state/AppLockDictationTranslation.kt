package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.DictationTranslationAppLock
import kotlinx.coroutines.Job

/** Dictation can finish in an open app or within an authenticated background grace period. */
internal val AppLockController.dictationWorkAllowed: Boolean
    get() = foregroundWorkAllowed || notificationActionsAllowed

/** Choosing Send during the probe records the generation. Only a settled grant can admit disclosure. */
internal class AppLockDictationTranslation(
    private val lock: AppLockController,
) : DictationTranslationAppLock {
    /** Confirms App Lock admission in the same generation across the read. */
    override fun admittedGeneration(): Long? {
        val generation = lock.lockGeneration
        return generation.takeIf { lock.dictationWorkAllowed && it == lock.lockGeneration }
    }

    /** Accepts the same generation while the background credential probe is still pending. */
    override fun captureGeneration(): Long? =
        lock.lockGeneration.takeIf {
            (lock.dictationWorkAllowed || pendingGrace() != null) && it == lock.lockGeneration
        }

    /** Joins the same credential probe through a covered return, then waits for verified credentials. */
    override suspend fun awaitBackgroundGrace(generation: Long): Boolean {
        if (generation != lock.lockGeneration) return false
        val probeGeneration = lock.probeGeneration.get()
        val probe = pendingGrace(allowCoveredReturn = true) ?: return false
        probe.join()
        return !probe.isCancelled &&
            probeGeneration == lock.probeGeneration.get() &&
            probeGeneration == lock.verifiedBackgroundProbeGeneration
    }

    /** The deferred probe can finish a prior Send under the scrim. New choices still require an uncovered app. */
    private fun pendingGrace(allowCoveredReturn: Boolean = false): Job? {
        val uncovered = !lock.screenVisible && !lock.evaluationPending
        val allowed = uncovered || (allowCoveredReturn && lock.coveredForegroundReturn)
        if (!allowed || !lock.required || !lock.hasPendingBackgroundGrace()) return null
        return lock.activeProbeJob.get()?.takeIf { it.isActive }
    }
}
