package dev.ipf.whitenoise.android.audio

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds one recognition generation's terminal callback until its caller-owned audio is durable.
 *
 * A provider pipe can close before the microphone thread has sealed the final partial chunk. When
 * Paste or Send requested capture closure, waiting for both boundaries prevents the controller
 * from observing an empty queue and completing before the tail becomes available.
 * A fresh barrier is owned by every [ConversationDictationRecognitionSession] generation.
 */
internal class ConversationDictationCallerAudioCompletionBarrier(
    private val dispatch: (() -> Unit) -> Unit,
) {
    private val captureClosureRequired = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)

    /** Makes every subsequent terminal callback wait for the shared capture to close. */
    fun requireCaptureClosure() {
        captureClosureRequired.set(true)
    }

    /** Delivers a provider-microphone result through the same exactly-once generation fence. */
    fun deliverImmediately(delivery: () -> Unit) {
        dispatch { deliverOnce(delivery) }
    }

    /**
     * Waits for the active provider feed, then rechecks the stop boundary on the dispatch thread.
     * Rechecking after feed closure covers a Paste or Send click racing an already-returned result.
     */
    fun deliver(
        onFeedClosed: ((() -> Unit) -> Unit),
        onCaptureClosed: ((() -> Unit) -> Unit),
        delivery: () -> Unit,
    ) {
        onFeedClosed {
            dispatch {
                if (captureClosureRequired.get()) {
                    onCaptureClosed { dispatch { deliverOnce(delivery) } }
                } else {
                    deliverOnce(delivery)
                }
            }
        }
    }

    /** Drops a delivery that is still waiting, because its owner has taken the outcome another way. */
    fun retire() = delivered.set(true)

    /** Suppresses platform error/result duplicates for the same recognizer generation. */
    private fun deliverOnce(delivery: () -> Unit) {
        if (delivered.compareAndSet(false, true)) delivery()
    }
}
