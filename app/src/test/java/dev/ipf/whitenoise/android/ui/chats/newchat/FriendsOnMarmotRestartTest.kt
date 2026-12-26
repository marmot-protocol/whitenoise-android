package dev.ipf.whitenoise.android.ui.chats.newchat

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.common.rememberReadyPeopleSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration

/** A People you follow check finishes in a new process and updates the ready count with its page closed (#5928). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = FriendsOnMarmotWorkerTestApplication::class)
class FriendsOnMarmotRestartTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val application = ApplicationProvider.getApplicationContext<FriendsOnMarmotWorkerTestApplication>()
    private val requests = FriendsOnMarmotRequests(application)
    private val native = SavedAvailability()

    /** Queues scheduled work without running it, so the test decides when each process executes it. */
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
    }

    /** Ends the last process's background work. */
    @After
    fun endProcess() {
        application.fixtureState?.mutationsScope?.cancel()
    }

    /** The restarted app shows who was found before, then whoever its Worker finds, and never opens the page. */
    @Test
    fun aRestartedCheckUpdatesTheReadyCountWithThePageClosed() =
        runMainLooperTest {
            startProcess().friendsOnMarmot.forAccount(OWNER.label)!!.enter()
            // The process ends mid-check. The earlier start shows a restart that wrongly began over.
            val receipt =
                pendingReceipt().let {
                    it.copy(phase = FriendsOnMarmotRequestPhase.Running, startedAt = it.startedAt - SECONDS_CHECKED)
                }
            requests.write(OWNER_SCOPE, receipt)
            native.rows = listOf(follow(1, READY), follow(2, UNKNOWN), follow(3, UNKNOWN))
            endProcess()

            val restarted = startProcess()
            composeRule.setContent {
                val ready = rememberReadyPeopleSource(restarted, FollowedPeople.None)?.people ?: ReadyPeople.None
                Text("${ready.size} ready")
            }
            awaitText("1 ready")
            native.answers = listOf(follow(1, READY), follow(2, READY), follow(3, NOT_FOUND))

            assertEquals(Result.success(), worker(receipt.token).doWork())

            awaitText("2 ready")
            val finished = checkNotNull(requests.read(OWNER_SCOPE))
            assertEquals(receipt.token, finished.token)
            assertEquals(receipt.startedAt, finished.startedAt)
            assertEquals(FriendsOnMarmotRequestPhase.Done, finished.phase)
            assertEquals("the restarted app runs one check", 1, native.refreshes)
        }

    /** A bounded bootstrap wait can end with native start still running, which the Worker must not outrun. */
    @Test
    fun aCheckWaitsWhileNativeStartIsUnresolved() =
        runMainLooperTest {
            val app = startProcess()
            val receipt = FriendsOnMarmotRequest.new()
            requests.write(OWNER_SCOPE, receipt)
            val start = app.nativeStart.launched()

            assertEquals(Result.retry(), worker(receipt.token).doWork())
            assertEquals(receipt, requests.read(OWNER_SCOPE))
            assertEquals(0, native.refreshes)

            start.complete(kotlin.Result.success(Unit))
            app.nativeStart.finish()
            native.answers = listOf(follow(1, READY))
            assertEquals(Result.success(), worker(receipt.token).doWork())
            assertEquals(1, native.refreshes)
        }

    /** A process ready for its signed-in account, installed as the one the Worker finds. */
    private fun startProcess(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = application,
            draftStore = DraftStore.forContext(application),
            accountIdHexResolver = { null },
            accounts = listOf(OWNER),
            activeAccountRef = OWNER.label,
            initialMarmotRuntime = AppMarmotRuntime("friends-restart", native.marmot()),
        ).apply {
            bootstrapCompleted = true
            networkNotificationRecoverySuppressed = true
            network.hasActiveNetworkSnapshot = true
            // Availability is read only once the app is ready; the setter is private to startup.
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(this, AppPhase.Ready)
            application.fixtureState = this
        }

    /** Waits for opening the page to save its request. */
    private suspend fun pendingReceipt(): FriendsOnMarmotRequest {
        while (requests.read(OWNER_SCOPE)?.pendingToken == null) delay(1)
        return checkNotNull(requests.read(OWNER_SCOPE))
    }

    /** Waits for a recomposition to show [text]. */
    private suspend fun awaitText(text: String) {
        while (composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty()) delay(1)
        composeRule.onNodeWithText(text).assertIsDisplayed()
    }

    /** Runs [block] while the main looper keeps moving, as it does for a live app. */
    private fun runMainLooperTest(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val test = async(block = block)
            withTimeout(TIMEOUT_MILLIS) {
                while (!test.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
                    delay(1)
                }
                test.await()
            }
        }

    /** The Worker Android starts for [token]. */
    private fun worker(token: String): FriendsOnMarmotWorker =
        TestListenableWorkerBuilder
            .from<FriendsOnMarmotWorker>(application, FriendsOnMarmotWorker::class.java)
            .setInputData(FriendsOnMarmotWorker.workRequest(OWNER_SCOPE, token).workSpec.input)
            .build()

    /** MDK's saved follow answers, which outlive a process. [answers] are what the next refresh finds. */
    private class SavedAvailability {
        @Volatile
        var rows = listOf(follow(1, UNKNOWN), follow(2, UNKNOWN), follow(3, UNKNOWN))

        @Volatile
        var answers = emptyList<FollowAvailabilityFfi>()

        @Volatile
        var refreshes = 0

        /** One process's runtime over the saved rows. */
        fun marmot(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "followAvailabilityPage" -> FollowAvailabilityPageFfi(rows, null)
                    "followAvailabilityStatus" -> status()
                    "refreshFollowAvailability" -> {
                        refreshes++
                        rows = answers
                        status()
                    }
                    "pauseMaintenance", "resumeMaintenance" -> Unit
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> null
                    "toString" -> "FriendsRestartFixture"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> error("Unexpected fixture call: ${method.name}")
                }
            } as MarmotInterface

        /** The status of the last refresh. */
        private fun status(): FollowAvailabilityRefreshStatusFfi {
            val idle = refreshes == 0
            val phase =
                if (idle) FollowAvailabilityRefreshPhaseFfi.IDLE else FollowAvailabilityRefreshPhaseFfi.COMPLETE
            return FollowAvailabilityRefreshStatusFfi(refreshes.toULong(), phase, 0u, 0u, 0u, 0u, 0u, 0u, false)
        }
    }

    private companion object {
        val OWNER = StateRecords.accountSummary(label = "fixture-account", accountIdHex = "b".repeat(64))
        val OWNER_SCOPE = sha256Hex("follow-availability\u0000${OWNER.label}\u0000${OWNER.accountIdHex}")
        val READY = FollowAvailabilityStateFfi.READY
        val NOT_FOUND = FollowAvailabilityStateFfi.NOT_FOUND
        val UNKNOWN = FollowAvailabilityStateFfi.UNKNOWN
        const val TIMEOUT_MILLIS = 20_000L
        const val FRESH_SECONDS = 900L

        /** How long the check had been running when its process ended. */
        const val SECONDS_CHECKED = 60L

        /** One follow whose answer, if it has one, is current. */
        fun follow(
            index: Int,
            state: FollowAvailabilityStateFfi,
        ): FollowAvailabilityFfi {
            val checkedAt = (System.currentTimeMillis() / 1_000L).takeUnless { state == UNKNOWN }
            return FollowAvailabilityFfi(
                index.toString(16).padStart(64, '0'),
                state,
                checkedAt?.toULong(),
                checkedAt?.plus(FRESH_SECONDS)?.toULong(),
                null,
                FollowAvailabilitySourceFfi.NETWORK,
            )
        }
    }
}
