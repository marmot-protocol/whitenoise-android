package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.cleanup
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.hex
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The page's wiring: the visit follows the page's lifecycle and composition, and Back returns to New message. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FriendsOnMarmotVisitTest {
    @get:Rule val rule = createComposeRule()

    /** Backgrounding the app or leaving the page cancels MDK's refresh; returning starts a fresh visit. */
    @Test
    fun visitStopsInTheBackgroundAndWhenLeftAndStartsAgainOnReturn() {
        val owner = TestLifecycleOwner()
        val reader = RunningReader()
        var shown by mutableStateOf(true)
        lateinit var discovery: FriendsOnMarmotDiscovery
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val scope = rememberCoroutineScope()
                discovery = remember { FriendsOnMarmotDiscovery(reader, scope, cleanup(scope)) }
                if (shown) FriendsOnMarmotVisit(discovery, ready = true, creatingHex = null, back = {})
            }
        }
        rule.waitForIdle()
        assertEquals(1, reader.refreshes)

        rule.runOnUiThread {
            owner.handle(Lifecycle.Event.ON_PAUSE)
            owner.handle(Lifecycle.Event.ON_STOP)
        }
        rule.waitForIdle()
        assertEquals(listOf(1uL), reader.cancelled)
        assertEquals(FriendsOnMarmotPhase.Idle, discovery.state.value.phase)

        rule.runOnUiThread {
            owner.handle(Lifecycle.Event.ON_START)
            owner.handle(Lifecycle.Event.ON_RESUME)
        }
        rule.waitForIdle()
        assertEquals(2, reader.refreshes)

        rule.runOnUiThread {
            shown = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        assertEquals(listOf(1uL, 2uL), reader.cancelled)
        assertEquals(FriendsOnMarmotPhase.Idle, discovery.state.value.phase)
    }

    /** Back is ignored while a tapped person's chat is being created, as on New message. */
    @Test
    fun backReturnsToNewMessageUnlessAChatIsBeingCreated() {
        var backs = 0
        var creatingHex by mutableStateOf<String?>(hex(0))
        var dispatcher: OnBackPressedDispatcher? = null
        rule.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            val scope = rememberCoroutineScope()
            val discovery = remember { FriendsOnMarmotDiscovery(RunningReader(), scope, cleanup(scope)) }
            FriendsOnMarmotVisit(discovery, ready = false, creatingHex = creatingHex, back = { backs++ })
        }
        rule.waitForIdle()

        rule.runOnUiThread { checkNotNull(dispatcher).onBackPressed() }
        rule.waitForIdle()
        assertEquals(0, backs)

        creatingHex = null
        rule.waitForIdle()
        rule.runOnUiThread { checkNotNull(dispatcher).onBackPressed() }
        rule.waitForIdle()
        assertEquals(1, backs)
    }

    /** One unchecked follow; each refresh stays running until the visit's cleanup cancels it. */
    private class RunningReader : FollowAvailabilityReader {
        var refreshes = 0
        val cancelled = mutableListOf<ULong>()
        private var running: ULong? = null

        override suspend fun page(
            after: String?,
            limit: UInt,
        ) = FollowAvailabilityPageFfi(
            listOf(
                FollowAvailabilityFfi(
                    hex(0),
                    FollowAvailabilityStateFfi.UNKNOWN,
                    null,
                    null,
                    null,
                    FollowAvailabilitySourceFfi.NETWORK,
                ),
            ),
            null,
        )

        override suspend fun status(): FollowAvailabilityRefreshStatusFfi {
            val phase =
                if (running != null) {
                    FollowAvailabilityRefreshPhaseFfi.RUNNING
                } else {
                    FollowAvailabilityRefreshPhaseFfi.IDLE
                }
            return FollowAvailabilityRefreshStatusFfi(running, phase, 1u, 0u, 0u, 0u, 0u, 0u, false)
        }

        override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi {
            running = (++refreshes).toULong()
            awaitCancellation()
        }

        override suspend fun cancel(operationId: ULong): Boolean {
            cancelled += operationId
            running = null
            return true
        }
    }

    /** A resumed lifecycle the test moves by hand. */
    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)

        override val lifecycle: Lifecycle = registry

        init {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        /** Dispatches [event] to every observer. */
        fun handle(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }
}
