package dev.ipf.whitenoise.android.updates

import java.util.concurrent.CopyOnWriteArrayList

/** Process-local lifecycle state used to keep app-update OS notifications background-only. */
internal object AppUpdateForegroundState {
    @Volatile
    private var foreground: Boolean = false
    private val foregroundListeners = CopyOnWriteArrayList<() -> Unit>()

    var isForeground: Boolean
        get() = foreground
        set(value) {
            val resumed = value && !foreground
            foreground = value
            if (resumed) {
                foregroundListeners.forEach { listener -> runCatching { listener() } }
            }
        }

    fun shouldPostBackgroundNotification(): Boolean = !foreground

    /** Registers a callback invoked whenever the app transitions from background to foreground. */
    fun addForegroundListener(listener: () -> Unit): () -> Unit {
        foregroundListeners += listener
        return { foregroundListeners -= listener }
    }
}
