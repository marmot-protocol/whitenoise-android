package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.onboarding.setup.markReadFailedForAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = FriendsOnMarmotWorkerTestApplication::class)
class FriendsOnMarmotWorkerTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private lateinit var application: FriendsOnMarmotWorkerTestApplication
    private lateinit var requests: FriendsOnMarmotRequests

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        requests = FriendsOnMarmotRequests(application)
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
    }

    @After
    fun cancelFixtureMutations() {
        application.fixtureState?.mutationsScope?.cancel()
    }

    @Test
    fun requestAndOriginalStartSurviveReopeningTheStore() =
        runTest {
            val request = FriendsOnMarmotRequest("same-token", 1_800_000_000L, FriendsOnMarmotRequestPhase.Running)
            requests.write(ACCOUNT, request)
            val reopened = FriendsOnMarmotRequests(application)
            assertEquals(request, reopened.read(ACCOUNT))
            val completed = request.copy(phase = FriendsOnMarmotRequestPhase.Done)
            reopened.write(ACCOUNT, completed)
            assertEquals(completed, requests.read(ACCOUNT))
            assertNull(requests.read(ACCOUNT)?.pendingToken)
        }

    /** The scheduler dedupes the token and enforces the connection even with no visible screen. */
    @Test
    fun duplicateEntranceKeepsOneConnectedSpecForTheSameReceipt() =
        runTest {
            val request = FriendsOnMarmotRequest.new()
            val manager = WorkManager.getInstance(application)
            requests.write(ACCOUNT, request)
            repeat(2) { FriendsOnMarmotWorker.enqueue(manager, ACCOUNT, request.token) }
            val name = FriendsOnMarmotWorker.workName(ACCOUNT, request.token)
            val specs = manager.getWorkInfosForUniqueWorkFlow(name).first()
            assertEquals(1, specs.size)
            assertEquals(WorkInfo.State.ENQUEUED, specs.single().state)
            assertEquals(NetworkType.CONNECTED, specs.single().constraints.requiredNetworkType)
            assertEquals(request, requests.read(ACCOUNT))
        }

    @Test
    fun repeatedInterruptedStartsKeepTheNextScheduleWithinTwoMinutesAtEightAttempts() {
        val work = FriendsOnMarmotWorker.workRequest(ACCOUNT, "interrupted").workSpec
        val enqueuedAt = 1_800_000_000_000L
        work.lastEnqueueTime = enqueuedAt
        work.runAttemptCount = 8
        assertEquals(enqueuedAt + 120_000L, work.calculateNextRunTime())
    }

    /** An old WorkManager input cannot use the new authorization for the same account. */
    @Test
    fun signOutAndSameAccountSignInDoNotRestoreTheRetiredRequest() =
        runTest {
            val old = FriendsOnMarmotRequest.new()
            requests.write(ACCOUNT, old)
            requests.write(ACCOUNT, null)
            val fresh = FriendsOnMarmotRequest.new()
            requests.write(ACCOUNT, fresh)
            assertEquals(Result.success(), worker(old.token).doWork())
            assertEquals(fresh, requests.read(ACCOUNT))
            assertNull(application.initializedAppState())
        }

    @Test
    fun aFinishedRequestDoesNotStartTheRuntimeAgain() =
        runTest {
            val done = FriendsOnMarmotRequest.new().copy(phase = FriendsOnMarmotRequestPhase.Done)
            requests.write(ACCOUNT, done)
            assertEquals(Result.success(), worker(done.token).doWork())
            assertNull(application.initializedAppState())
        }

    /** A current Done receipt is reused; re-entry after expiry admits a new connected request. */
    @Test
    fun reenteringAfterCachedAnswersExpireQueuesNewConnectedRequest() =
        runMainLooperTest {
            val done = FriendsOnMarmotRequest("done", nowSeconds() - 1_800L, FriendsOnMarmotRequestPhase.Done)
            val negative = row(1, NOT_FOUND, nowSeconds(), nowSeconds() + 900L)
            val fixture = AvailabilityFixture(listOf(negative))
            val discovery = installFixture(fixture)
            requests.write(OWNER_SCOPE, done)

            discovery.enter()
            assertEquals(0, discovery.state.first { it.loaded && it.phase == FriendsOnMarmotPhase.Done }.missing)
            assertEquals(done, requests.read(OWNER_SCOPE))
            assertTrue(ownerSpecs().first().isEmpty())

            fixture.rows = listOf(row(1, UNKNOWN, done.startedAt, done.startedAt + 900L))
            discovery.enter()
            val specs = ownerSpecs().first { it.isNotEmpty() }
            val pending = checkNotNull(requests.read(OWNER_SCOPE))
            assertNotEquals(done.token, pending.token)
            assertEquals(FriendsOnMarmotRequestPhase.Queued, pending.phase)
            assertEquals(WorkInfo.State.ENQUEUED, specs.single().state)
            assertEquals(NetworkType.CONNECTED, specs.single().constraints.requiredNetworkType)
            assertEquals(0, fixture.refreshes.get())
        }

    @Test
    fun reenteringRestoresPartialResultUntilExplicitRetry() =
        runMainLooperTest {
            val done = FriendsOnMarmotRequest.new().copy(phase = FriendsOnMarmotRequestPhase.Done)
            val fixture =
                AvailabilityFixture(
                    listOf(row(1, NOT_FOUND, done.startedAt), row(2, UNKNOWN), row(3, UNKNOWN, done.startedAt)),
                )
            val discovery = installFixture(fixture)
            requests.write(OWNER_SCOPE, done)

            discovery.enter()
            val restored = discovery.state.first { it.loaded && it.phase == FriendsOnMarmotPhase.Done }
            assertEquals(1, restored.unchecked)
            assertEquals(1, restored.failed)
            assertEquals(done, requests.read(OWNER_SCOPE))
            assertTrue(ownerSpecs().first().isEmpty())

            discovery.start()
            assertEquals(WorkInfo.State.ENQUEUED, ownerSpecs().first { it.isNotEmpty() }.single().state)
            assertNotEquals(done.token, checkNotNull(requests.read(OWNER_SCOPE)?.pendingToken))
        }

    @Test
    fun reconciliationReschedulesOnlyTheLinkedPendingReceiptWithoutOpeningDiscovery() =
        runMainLooperTest {
            val state = installFixtureState(AvailabilityFixture(emptyList()))
            val owner = state.friendsOnMarmot
            val pending =
                FriendsOnMarmotRequest.new().copy(phase = FriendsOnMarmotRequestPhase.Running, recoveryFailures = 2)
            val terminal = pending.copy(phase = FriendsOnMarmotRequestPhase.Done)
            val manager = WorkManager.getInstance(application)
            val orphanName = FriendsOnMarmotWorker.workName(ACCOUNT, pending.token)
            requests.write(OWNER_SCOPE, terminal)
            requests.write(ACCOUNT, pending)

            owner.reconcile()
            assertTrue(ownerSpecs().first().isEmpty())
            assertEquals(terminal, requests.read(OWNER_SCOPE))
            assertNull(requests.read(ACCOUNT))
            assertTrue(manager.getWorkInfosForUniqueWorkFlow(orphanName).first().isEmpty())

            requests.write(OWNER_SCOPE, pending)
            owner.reconcile()
            val scheduled = ownerSpecs().first().single()
            assertEquals(NetworkType.CONNECTED, scheduled.constraints.requiredNetworkType)
            assertEquals(WorkInfo.State.ENQUEUED, scheduled.state)
            val name = FriendsOnMarmotWorker.workName(OWNER_SCOPE, pending.token)
            val unique =
                manager
                    .getWorkInfosForUniqueWorkFlow(name)
                    .first()
                    .single()
            assertEquals(scheduled.id, unique.id)

            owner.reconcile()
            assertEquals(scheduled.id, ownerSpecs().first().single().id)
            assertEquals(pending, requests.read(OWNER_SCOPE))
        }

    /** A failed receipt read exposes Retry and schedules nothing until the cache of receipts is readable again. */
    @Test
    fun receiptReadFailureOffersRetryWithoutCreatingWork() =
        runMainLooperTest {
            val discovery = installFixture(AvailabilityFixture(emptyList()))
            val preferences = application.getSharedPreferences("friends_on_marmot_requests", Context.MODE_PRIVATE)
            assertTrue(preferences.edit().putInt(OWNER_SCOPE, 1).commit())

            discovery.enter()
            assertNotNull(discovery.state.first { it.phase == FriendsOnMarmotPhase.Failed }.error)
            assertEquals(1, preferences.getInt(OWNER_SCOPE, 0))
            assertTrue(ownerSpecs().first().isEmpty())

            assertTrue(preferences.edit().remove(OWNER_SCOPE).commit())
            discovery.start()
            assertEquals(WorkInfo.State.ENQUEUED, ownerSpecs().first { it.isNotEmpty() }.single().state)
            assertEquals(FriendsOnMarmotRequestPhase.Queued, requests.read(OWNER_SCOPE)?.phase)
        }

    /** Worker's last round keeps the first round's negative answer in the check counts after its TTL elapses. */
    @Test
    fun workerCompletesLongCheckAfterAnEarlierNegativeExpires() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest("long", nowSeconds() - 1_800L, FriendsOnMarmotRequestPhase.Queued)
            val unknown = row(1, UNKNOWN)
            val second = row(2, UNKNOWN)
            val earlier = row(1, NOT_FOUND, request.startedAt + 1L, request.startedAt + 901L)
            val fixture =
                AvailabilityFixture(
                    initialRows = listOf(unknown, second),
                    rounds =
                        listOf(
                            listOf(earlier, second),
                            listOf(earlier.copy(state = UNKNOWN), row(2, NOT_FOUND, nowSeconds(), nowSeconds() + 900L)),
                        ),
                )
            val discovery = installFixture(fixture)
            requests.write(OWNER_SCOPE, request)

            assertEquals(Result.success(), worker(request.token, OWNER_SCOPE).doWork())
            assertEquals(request.copy(phase = FriendsOnMarmotRequestPhase.Done), requests.read(OWNER_SCOPE))
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(2, discovery.state.value.checked)
            assertEquals(0, discovery.state.value.missing)
            assertEquals(2, fixture.refreshes.get())
        }

    /** A high scheduler start count and repeated offline wakes leave the same work authorized for reconnect. */
    @Test
    fun workerResumesAfterRepeatedOfflineAndSystemRestarts() =
        runMainLooperTest {
            val request =
                FriendsOnMarmotRequest.new().copy(phase = FriendsOnMarmotRequestPhase.Running, recoveryFailures = 2)
            val fixture =
                AvailabilityFixture(
                    initialRows = listOf(row(1, UNKNOWN)),
                    rounds = listOf(listOf(row(1, NOT_FOUND, request.startedAt, request.startedAt + 900L))),
                )
            val discovery = installFixture(fixture)
            val state = checkNotNull(application.fixtureState)
            state.network.hasActiveNetworkSnapshot = false
            requests.write(OWNER_SCOPE, request)

            repeat(6) { attempt ->
                assertEquals(Result.retry(), worker(request.token, OWNER_SCOPE, runAttemptCount = attempt).doWork())
                assertEquals(request, requests.read(OWNER_SCOPE))
            }
            assertEquals(0, fixture.refreshes.get())

            state.network.hasActiveNetworkSnapshot = true
            assertEquals(Result.success(), worker(request.token, OWNER_SCOPE, runAttemptCount = 12).doWork())
            assertEquals(
                request.copy(phase = FriendsOnMarmotRequestPhase.Done, recoveryFailures = 0),
                requests.read(OWNER_SCOPE),
            )
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(1, fixture.refreshes.get())
        }

    /** Recoverable bootstrap failures persist across Workers and exhaust the same number of retries as before. */
    @Test
    fun connectedUnavailableInventoryUsesPersistedFailureBudget() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest("legacy-token", nowSeconds(), FriendsOnMarmotRequestPhase.Queued)
            val fixture = AvailabilityFixture(emptyList())
            installFixture(fixture)
            val state = checkNotNull(application.fixtureState)
            state.accountListLoaded = false
            val preferences = application.getSharedPreferences("friends_on_marmot_requests", Context.MODE_PRIVATE)
            val legacyReceipt = "${request.token}|${request.startedAt}|Queued"
            assertTrue(preferences.edit().putString(OWNER_SCOPE, legacyReceipt).commit())
            assertEquals(request, requests.read(OWNER_SCOPE))

            repeat(4) { priorFailures ->
                assertEquals(Result.retry(), worker(request.token, OWNER_SCOPE, runAttemptCount = 12).doWork())
                val reopened = FriendsOnMarmotRequests(application)
                assertEquals(request.copy(recoveryFailures = priorFailures + 1), reopened.read(OWNER_SCOPE))
            }

            state.network.hasActiveNetworkSnapshot = false
            assertEquals(Result.retry(), worker(request.token, OWNER_SCOPE, runAttemptCount = 12).doWork())
            assertEquals(request.copy(recoveryFailures = 4), requests.read(OWNER_SCOPE))

            state.network.hasActiveNetworkSnapshot = true
            assertEquals(Result.success(), worker(request.token, OWNER_SCOPE, runAttemptCount = 12).doWork())
            assertEquals(request.copy(phase = FriendsOnMarmotRequestPhase.Failed), requests.read(OWNER_SCOPE))
            assertEquals(0, fixture.refreshes.get())
        }

    @Test
    fun persistentSetupReadFailureUsesTheConnectedRecoveryBudget() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest.new()
            val fixture = AvailabilityFixture(emptyList()).apply { failSetupRead = true }
            val state = installFixtureState(fixture)
            state.accountSetup.markReadFailedForAccount(OWNER.label)
            requests.write(OWNER_SCOPE, request)

            repeat(4) { priorFailures ->
                assertEquals(Result.retry(), worker(request.token, OWNER_SCOPE).doWork())
                assertEquals(request.copy(recoveryFailures = priorFailures + 1), requests.read(OWNER_SCOPE))
            }
            assertEquals(Result.success(), worker(request.token, OWNER_SCOPE).doWork())
            assertEquals(request.copy(phase = FriendsOnMarmotRequestPhase.Failed), requests.read(OWNER_SCOPE))
            assertEquals(0, fixture.refreshes.get())
        }

    private fun ownerSpecs(): Flow<List<WorkInfo>> {
        val manager = WorkManager.getInstance(application)
        return manager.getWorkInfosByTagFlow(FriendsOnMarmotWorker.workTag(OWNER_SCOPE))
    }

    private fun installFixture(fixture: AvailabilityFixture): FriendsOnMarmotDiscovery =
        checkNotNull(installFixtureState(fixture).friendsOnMarmot.forAccount(OWNER.label))

    private fun installFixtureState(fixture: AvailabilityFixture): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = application,
                draftStore = DraftStore.forContext(application),
                accountIdHexResolver = { null },
                accounts = listOf(OWNER),
                activeAccountRef = OWNER.label,
                initialMarmotRuntime = AppMarmotRuntime("friends-worker", fixture.marmot),
            ).apply {
                bootstrapCompleted = true
                networkNotificationRecoverySuppressed = true
                network.hasActiveNetworkSnapshot = true
            }
        application.fixtureState = state
        return state
    }

    private fun runMainLooperTest(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val test = async(block = block)
            withTimeout(20_000L) {
                while (!test.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
                    delay(1)
                }
                test.await()
            }
        }

    private fun worker(
        token: String,
        accountScope: String = ACCOUNT,
        runAttemptCount: Int = 0,
    ): FriendsOnMarmotWorker =
        TestListenableWorkerBuilder
            .from<FriendsOnMarmotWorker>(application, FriendsOnMarmotWorker::class.java)
            .setInputData(FriendsOnMarmotWorker.workRequest(accountScope, token).workSpec.input)
            .setRunAttemptCount(runAttemptCount)
            .build()

    private class AvailabilityFixture(
        initialRows: List<FollowAvailabilityFfi>,
        private val rounds: List<List<FollowAvailabilityFfi>> = emptyList(),
    ) {
        @Volatile
        var rows = initialRows

        @Volatile
        var failSetupRead = false

        val refreshes = AtomicInteger()

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "followAvailabilityPage" -> {
                        assertEquals(OWNER.accountIdHex, args?.firstOrNull())
                        FollowAvailabilityPageFfi(rows, null)
                    }
                    "followAvailabilityStatus" -> {
                        assertEquals(OWNER.accountIdHex, args?.firstOrNull())
                        status()
                    }
                    "refreshFollowAvailability" -> {
                        assertEquals(OWNER.accountIdHex, args?.firstOrNull())
                        rows = rounds[refreshes.getAndIncrement()]
                        status()
                    }
                    "pauseMaintenance", "resumeMaintenance" -> Unit
                    "onboardingRecoveryRequired" -> {
                        check(!failSetupRead) { "Unavailable onboarding status" }
                        false
                    }
                    "onboardingSnapshot" -> null
                    "toString" -> "FriendsOnMarmotWorkerFixture"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> error("Unexpected fixture call: ${method.name}")
                }
            } as MarmotInterface

        private fun status(): FollowAvailabilityRefreshStatusFfi {
            val completed = refreshes.get()
            val phase =
                if (completed == 0) {
                    FollowAvailabilityRefreshPhaseFfi.IDLE
                } else {
                    FollowAvailabilityRefreshPhaseFfi.COMPLETE
                }
            return FollowAvailabilityRefreshStatusFfi(completed.toULong(), phase, 0u, 0u, 0u, 0u, 0u, 0u, false)
        }
    }

    private companion object {
        val ACCOUNT = "a".repeat(64)
        val OWNER = StateRecords.accountSummary(label = "fixture-account", accountIdHex = "b".repeat(64))
        val OWNER_SCOPE = sha256Hex("follow-availability\u0000${OWNER.label}\u0000${OWNER.accountIdHex}")
        val NOT_FOUND = FollowAvailabilityStateFfi.NOT_FOUND
        val UNKNOWN = FollowAvailabilityStateFfi.UNKNOWN

        fun nowSeconds() = System.currentTimeMillis() / 1_000L

        fun row(
            index: Int,
            state: FollowAvailabilityStateFfi,
            checkedAt: Long? = null,
            freshUntil: Long? = null,
        ) = FollowAvailabilityFfi(
            index.toString(16).padStart(64, '0'),
            state,
            checkedAt?.toULong(),
            freshUntil?.toULong(),
            null,
            FollowAvailabilitySourceFfi.NETWORK,
        )
    }
}

/** Supplies a warm app state when the test needs a real worker to pass receipt admission. */
class FriendsOnMarmotWorkerTestApplication : MediaDecodeTestApplication() {
    internal var fixtureState: WhiteNoiseAppState? = null

    override val appState: WhiteNoiseAppState
        get() = fixtureState ?: super.appState
}
