package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.DictationTranslationAppLock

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
            (lock.dictationWorkAllowed || lock.pendingDictationGrace() != null) && it == lock.lockGeneration
        }

    /** Joins the active probe only if the captured generation still matches. */
    override suspend fun awaitBackgroundGrace(generation: Long) {
        if (generation == lock.lockGeneration) lock.pendingDictationGrace()?.join()
    }
}
