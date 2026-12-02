package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [rememberReadyPeopleSource] reads the active account's availability rows from MDK: a ready follow is marked, an
 * unavailable or unchecked follow is not, and a read still running for a previous account never marks the next one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReadyPeopleAccountTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val native = HeldAvailabilityReads()

    @After
    fun releaseReads() = native.stop()

    @Test
    fun onlyAReadyFollowIsMarkedReady() {
        native.release(ALICE)
        val state = appState()
        var source: ReadyPeopleSource? = null
        composeRule.setContent { source = rememberReadyPeopleSource(state, FollowedPeople.None) }

        composeRule.waitUntil(TIMEOUT_MILLIS) { source?.people != ReadyPeople.None }
        composeRule.runOnIdle {
            val people = requireNotNull(source).people
            assertTrue(people.contains(AVAILABLE_HEX))
            assertFalse(people.contains(UNAVAILABLE_HEX))
            assertFalse(people.contains(UNCHECKED_HEX))
        }
    }

    @Test
    fun aReadForThePreviousAccountNeverMarksTheNextAccount() {
        val state = appState()
        var source: ReadyPeopleSource? = null
        composeRule.setContent { source = rememberReadyPeopleSource(state, FollowedPeople.None) }

        // Alice's read is held at the runtime while the app switches to Bob, whose own read is held too.
        composeRule.waitUntil(TIMEOUT_MILLIS) { native.reads(ALICE) == 1 }
        composeRule.runOnIdle { setActiveAccount(state, BOB) }
        // Robolectric runs the snapshot apply that triggers recomposition only when the main looper idles.
        composeRule.waitForIdle()
        composeRule.waitUntil("the source follows Bob", TIMEOUT_MILLIS) { source?.accountRef == BOB }
        composeRule.waitUntil("Bob's read starts", TIMEOUT_MILLIS) { native.reads(BOB) == 1 }
        native.release(ALICE)
        // Once only Bob's held read is still running, Alice's answer has gone back to the app; idling delivers it.
        composeRule.waitUntil("Alice's read returns", TIMEOUT_MILLIS) {
            native.finished(ALICE) == 1 && native.running() == 1
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(BOB, requireNotNull(source).accountRef)
            assertFalse(requireNotNull(source).people.contains(AVAILABLE_HEX))
        }

        native.release(BOB)
        composeRule.waitUntil("Bob's read returns", TIMEOUT_MILLIS) {
            native.finished(BOB) == 1 && native.running() == 0
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val people = requireNotNull(source).people
            assertTrue(people.contains(BOB_READY_HEX))
            assertFalse(people.contains(AVAILABLE_HEX))
        }
    }

    private fun appState(): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(EmptyDraftPersistence),
                accountIdHexResolver = { null },
                accounts =
                    listOf(
                        AccountSummaryFfi(ALICE, ALICE_HEX, true, false, false, true, false),
                        AccountSummaryFfi(BOB, BOB_HEX, true, false, false, true, false),
                    ),
                activeAccountRef = ALICE,
                initialMarmotRuntime = AppMarmotRuntime("ready-people-account-test", native.marmot),
                marmotIoDispatcher = native.dispatcher,
            )
        // Availability is read only once the app is ready; the setter is private to startup.
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(state, AppPhase.Ready)
        return state
    }

    private fun setActiveAccount(
        state: WhiteNoiseAppState,
        accountRef: String,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(state, accountRef)
    }

    /**
     * A runtime whose availability page reads wait until their account is released. Alice follows one ready, one
     * unavailable and one unchecked person; Bob follows the same person, not yet checked for him, and another who is
     * ready. Any other native call fails as if the runtime had not started.
     */
    private class HeldAvailabilityReads {
        private val pool = Executors.newCachedThreadPool() as ThreadPoolExecutor
        private val gates = ConcurrentHashMap<String, CountDownLatch>()
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        private val done = ConcurrentHashMap<String, AtomicInteger>()

        val dispatcher = pool.asCoroutineDispatcher()

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "followAvailabilityPage" -> {
                        val account = args!![0] as String
                        counts.getOrPut(account) { AtomicInteger() }.incrementAndGet()
                        check(gate(account).await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Read held too long" }
                        done.getOrPut(account) { AtomicInteger() }.incrementAndGet()
                        FollowAvailabilityPageFfi(rowsFor(account), null)
                    }
                    "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "toString" -> "HeldAvailabilityReads"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw IllegalArgumentException("Marmot is not initialized")
                }
            } as MarmotInterface

        /** How many availability reads for [account] reached the runtime. */
        fun reads(account: String): Int = counts[account]?.get() ?: 0

        /** How many availability reads for [account] returned. */
        fun finished(account: String): Int = done[account]?.get() ?: 0

        /** How many runtime calls are still running, including the dispatch of their answer back to the caller. */
        fun running(): Int = pool.activeCount

        fun release(account: String) = gate(account).countDown()

        fun stop() {
            gates.values.forEach(CountDownLatch::countDown)
            dispatcher.close()
        }

        private fun gate(account: String) = gates.getOrPut(account) { CountDownLatch(1) }

        private fun rowsFor(account: String): List<FollowAvailabilityFfi> =
            if (account == ALICE) {
                listOf(
                    row(AVAILABLE_HEX, FollowAvailabilityStateFfi.READY),
                    row(UNAVAILABLE_HEX, FollowAvailabilityStateFfi.NOT_FOUND),
                    row(UNCHECKED_HEX, FollowAvailabilityStateFfi.UNKNOWN),
                )
            } else {
                listOf(
                    row(AVAILABLE_HEX, FollowAvailabilityStateFfi.UNKNOWN),
                    row(BOB_READY_HEX, FollowAvailabilityStateFfi.READY),
                )
            }

        private fun row(
            hex: String,
            state: FollowAvailabilityStateFfi,
        ) = FollowAvailabilityFfi(hex, state, 1uL, null, null, FollowAvailabilitySourceFfi.NETWORK)
    }

    private object EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ALICE = "alice"
        const val BOB = "bob"
        const val TIMEOUT_MILLIS = 5_000L
        val ALICE_HEX = "11".repeat(32)
        val BOB_HEX = "22".repeat(32)
        val AVAILABLE_HEX = "aa".repeat(32)
        val UNAVAILABLE_HEX = "bb".repeat(32)
        val UNCHECKED_HEX = "cc".repeat(32)
        val BOB_READY_HEX = "dd".repeat(32)
    }
}
