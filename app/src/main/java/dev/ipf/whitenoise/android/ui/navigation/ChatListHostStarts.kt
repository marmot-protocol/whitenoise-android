package dev.ipf.whitenoise.android.ui.navigation

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * Counts started shell Activities for the process-owned chat list, which otherwise stays visible to navigation and
 * keeps sorting, publishing and enriching rows on Main while the app is in the background. A finishing Activity can
 * stop after its replacement starts, so each host contributes its own transitions. Activity ON_START precedes window
 * attachment, so a started host flushes before its first composition.
 */
internal class ChatListHostStarts(
    private val apply: (Boolean) -> Unit,
) {
    private var startedHosts: Int? = null

    /** Null until a host registers, so a shell without an Activity host keeps publishing as before. */
    val anyStarted: Boolean?
        get() = startedHosts?.let { it > 0 }

    /** Observes [lifecycle] for its whole life; its ON_DESTROY reports a stop if one is still owed. */
    fun observe(lifecycle: Lifecycle) {
        var started = false
        if (startedHosts == null) {
            startedHosts = 0
            apply(false)
        }
        lifecycle.addObserver(
            LifecycleEventObserver { source, _ ->
                val now = source.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (now != started) {
                    started = now
                    val count = (startedHosts ?: 0) + if (now) 1 else -1
                    startedHosts = count
                    apply(count > 0)
                }
            },
        )
    }
}
