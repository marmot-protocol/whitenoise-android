package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Counts host pauses and foreground snapshot captures. A pause stops frames, so a search placement running
 * meanwhile can time out in the background; the count lets it tell that apart from a real failure.
 */
internal class ConversationHostInterruptions {
    /** Advances at every pause or capture and survives the corresponding restore's completion. */
    var revision: Long = 0L
        private set

    /** True from a host pause until its resume, including before the transcript first anchors. */
    var paused by mutableStateOf(false)
        private set

    fun interrupt() {
        pr4735Log("host interrupt rev=$revision")
        revision++
    }

    fun pause() {
        pr4735Log("host pause rev=$revision")
        revision++
        paused = true
    }

    fun resume() {
        pr4735Log("host resume rev=$revision")
        paused = false
    }
}

/** Marks [interruptions] paused from each host ON_PAUSE until the matching ON_RESUME or disposal. */
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
@Composable
internal fun ConversationHostPauseEffect(
    lifecycleOwner: LifecycleOwner?,
    interruptions: ConversationHostInterruptions,
) {
    DisposableEffect(lifecycleOwner, interruptions) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> interruptions.pause()
                    Lifecycle.Event.ON_RESUME -> interruptions.resume()
                    else -> Unit
                }
            }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            interruptions.resume()
        }
    }
}
