package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class PickerMapLifecycleTest {
    private val calls = mutableListOf<String>()
    private val target =
        object : PickerMapLifecycleTarget {
            override fun onStart() {
                calls += "start"
            }

            override fun onResume() {
                calls += "resume"
            }

            override fun onPause() {
                calls += "pause"
            }

            override fun onStop() {
                calls += "stop"
            }
        }

    @Test
    fun attachingToAResumedHostStartsAndResumesTheMapOnce() {
        val lifecycle = PickerMapLifecycle(target)

        lifecycle.moveTo(Lifecycle.State.RESUMED)
        lifecycle.moveTo(Lifecycle.State.RESUMED)

        assertEquals(listOf("start", "resume"), calls)
    }

    @Test
    fun hostStopAndResumeArePassedThroughInOrder() {
        val host = Host()
        val lifecycle = PickerMapLifecycle(target)
        host.registry.addObserver(lifecycle)

        host.registry.currentState = Lifecycle.State.RESUMED
        host.registry.currentState = Lifecycle.State.CREATED
        host.registry.currentState = Lifecycle.State.RESUMED

        assertEquals(listOf("start", "resume", "pause", "stop", "start", "resume"), calls)
    }

    @Test
    fun detachingPausesAndStopsOnlyWhatIsRunning() {
        val lifecycle = PickerMapLifecycle(target)
        lifecycle.moveTo(Lifecycle.State.STARTED)

        lifecycle.moveTo(Lifecycle.State.CREATED)
        lifecycle.moveTo(Lifecycle.State.CREATED)

        assertEquals(listOf("start", "stop"), calls)
    }

    @Test
    fun attachingToAStoppedHostLeavesTheMapStopped() {
        val lifecycle = PickerMapLifecycle(target)

        lifecycle.moveTo(Lifecycle.State.CREATED)

        assertEquals(emptyList<String>(), calls)
    }

    private class Host : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }
}
