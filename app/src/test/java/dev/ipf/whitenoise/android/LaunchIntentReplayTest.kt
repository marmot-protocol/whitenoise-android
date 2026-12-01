package dev.ipf.whitenoise.android

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A recreated Activity routes the intent it gets back only while the route that intent started is still pending and
 * still the newest (#4509). After process death that intent is the task's original launch intent.
 */
@RunWith(RobolectricTestRunner::class)
class LaunchIntentReplayTest {
    private var generation = 0L
    private var pendingTap: Any? = null
    private var devicesRequest: Any? = null

    @Test
    fun aFirstCreationRoutesItsIntent() {
        assertTrue(create(savedState = null).routesLaunch)
    }

    @Test
    fun aLaunchRouteStillPendingIsRoutedAgainOnce() {
        val first = launch(startsTap = true)

        val restored = create(first.save())
        assertTrue("the pending tap is restored", restored.routesLaunch)
        restored.launched(startsTap = true)

        pendingTap = null
        assertFalse("once handled, it is not restored again", create(restored.save()).routesLaunch)
    }

    @Test
    fun aHandledLaunchRouteIsNotRoutedAgain() {
        val first = launch(startsTap = true)
        pendingTap = null

        assertFalse(create(first.save()).routesLaunch)
    }

    @Test
    fun aNewerRouteRetiresAPendingLaunchRoute() {
        val first = launch(startsTap = true)
        generation += 1

        assertFalse(create(first.save()).routesLaunch)
    }

    /** Pending state the launch did not start, such as a Devices request opened in the app, does not replay it. */
    @Test
    fun pendingStateTheLaunchDidNotStartDoesNotReplayIt() {
        val first = launch(startsTap = false)
        devicesRequest = Any()

        assertFalse(create(first.save()).routesLaunch)
    }

    @Test
    fun aRestoredIntentThatWasNotRoutedNeverReplays() {
        val first = launch(startsTap = false)
        val restored = create(first.save())
        assertFalse(restored.routesLaunch)
        restored.launched(startsTap = false, routed = false)
        pendingTap = Any()

        assertFalse(create(restored.save()).routesLaunch)
    }

    /** A launch tap held for the App Lock decision and replayed later still belongs to the launch route. */
    @Test
    fun aReplayedHeldLaunchTapKeepsTheLaunchRoutePending() {
        val first = launch(startsTap = false)
        first.replayHeldTap()

        assertTrue(create(first.save()).routesLaunch)
    }

    @Test
    fun aHeldTapReplayedAfterANewerRouteDoesNotReplayTheLaunch() {
        val first = launch(startsTap = false)
        generation += 1
        first.replayHeldTap()

        assertFalse(create(first.save()).routesLaunch)
    }

    @Test
    fun savedStateWithoutTheRecordDoesNotRoute() {
        assertFalse(create(Bundle()).routesLaunch)
    }

    private fun launch(startsTap: Boolean): Host = create(savedState = null).also { it.launched(startsTap) }

    private fun create(savedState: Bundle?): Host = Host(savedState)

    private inner class Host(
        savedState: Bundle?,
    ) : SavedStateRegistryOwner {
        private val registry = LifecycleRegistry.createUnsafe(this)
        private val controller = SavedStateRegistryController.create(this)
        private val replay = LaunchIntentReplay({ generation }) { listOf(pendingTap, devicesRequest) }
        val routesLaunch: Boolean

        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

        init {
            controller.performAttach()
            controller.performRestore(savedState)
            registry.currentState = Lifecycle.State.CREATED
            routesLaunch = replay.attach(savedStateRegistry, savedState)
        }

        /** Routes the creation intent, which advances the generation and may leave a tap pending. */
        fun launched(
            startsTap: Boolean,
            routed: Boolean = true,
        ) {
            if (routed && startsTap) {
                generation += 1
                pendingTap = Any()
            }
            replay.launched(routed)
        }

        /** Replays a held tap, which routes a target that stays pending. */
        fun replayHeldTap() {
            replay.continuing {
                generation += 1
                pendingTap = Any()
            }(Intent())
        }

        fun save(): Bundle = Bundle().also(controller::performSave)
    }
}
