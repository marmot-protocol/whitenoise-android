package dev.ipf.whitenoise.android.audio

/**
 * Process-local lease for capture features that share Android's microphone.
 *
 * Audio focus alone is not sufficient: a voice-note recorder can still be
 * finalizing its encoder after its UI disappears, while a speech recognizer
 * can outlive the conversation composable that started it. A stable owner
 * token keeps those paths mutually exclusive until the native capture resource
 * is actually released.
 */
class MicrophoneCaptureCoordinator {
    private val lock = Any()
    private var owner: Any? = null

    /** Claims the microphone for [candidate] when free, and reports whether [candidate] owns it. */
    fun tryAcquire(candidate: Any): Boolean =
        synchronized(lock) {
            if (owner == null) owner = candidate
            owner == candidate
        }

    /** Frees the microphone if [candidate] owns it. */
    fun release(candidate: Any) = synchronized(lock) { if (owner === candidate) owner = null }

    internal fun isOwnedBy(candidate: Any): Boolean = synchronized(lock) { owner === candidate }
}
