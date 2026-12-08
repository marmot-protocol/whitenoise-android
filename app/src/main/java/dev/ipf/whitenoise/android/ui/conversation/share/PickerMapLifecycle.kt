package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.maplibre.android.maps.MapView

/** The map view calls that follow the host lifecycle. */
internal interface PickerMapLifecycleTarget {
    fun onStart()

    fun onResume()

    fun onPause()

    fun onStop()
}

internal fun MapView.lifecycleTarget(): PickerMapLifecycleTarget {
    val view = this
    return object : PickerMapLifecycleTarget {
        override fun onStart() = view.onStart()

        override fun onResume() = view.onResume()

        override fun onPause() = view.onPause()

        override fun onStop() = view.onStop()
    }
}

/** Forwards lifecycle transitions to [target], keeping it in step with the host's current state. */
internal class PickerMapLifecycle(
    private val target: PickerMapLifecycleTarget,
) : LifecycleEventObserver {
    private var started = false
    private var resumed = false

    override fun onStateChanged(
        source: LifecycleOwner,
        event: Lifecycle.Event,
    ) = moveTo(source.lifecycle.currentState)

    fun moveTo(state: Lifecycle.State) {
        val wantStarted = state.isAtLeast(Lifecycle.State.STARTED)
        val wantResumed = state.isAtLeast(Lifecycle.State.RESUMED)
        if (wantStarted && !started) target.onStart().also { started = true }
        if (wantResumed && !resumed) target.onResume().also { resumed = true }
        if (!wantResumed && resumed) target.onPause().also { resumed = false }
        if (!wantStarted && started) target.onStop().also { started = false }
    }
}
