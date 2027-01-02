package dev.ipf.whitenoise.android.audio

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Delivers a recorder milestone once, including observers added during publication. */
internal class ConversationDictationCaptureSignal {
    private val fired = AtomicBoolean(false)
    private val callbacks = ConcurrentLinkedQueue<() -> Unit>()

    val published: Boolean get() = fired.get()

    fun observe(callback: () -> Unit) {
        if (published) {
            callback()
            return
        }
        callbacks.add(callback)
        if (published && callbacks.remove(callback)) callback()
    }

    fun publish() {
        if (!fired.compareAndSet(false, true)) return
        while (callbacks.isNotEmpty()) callbacks.poll()?.invoke()
    }
}
