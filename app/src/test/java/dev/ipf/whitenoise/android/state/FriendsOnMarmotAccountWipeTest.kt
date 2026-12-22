package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotPhase
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequest
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequestPhase
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequests
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotWorkResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Covers account-scoped discovery authorization through the real destructive-wipe entry point. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FriendsOnMarmotAccountWipeTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context = RuntimeEnvironment.getApplication()
    private val requests = FriendsOnMarmotRequests(context)

    /** Uses WorkManager's test scheduler for the production cancellation path. */
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    /** The sibling finishes the same request after the active account's wipe advances the generation. */
    @Test
    fun wipingTheActiveAccountKeepsAnInFlightCheckForTheOtherAccount() =
        runMainLooperTest {
            val survivorRequest = FriendsOnMarmotRequest.new()
            val wipedRequest = FriendsOnMarmotRequest.new()
            requests.write(SURVIVOR_SCOPE, survivorRequest)
            requests.write(WIPED_SCOPE, wipedRequest)
            val native = HeldDiscoveryRuntime(survivorRequest.startedAt.toULong())
            val state = appState(native.marmot)
            state.network.hasActiveNetworkSnapshot = true
            val owner = state.friendsOnMarmot
            val survivor = checkNotNull(owner.forAccount(SURVIVING))
            val generation = state.runtimeGeneration
            val survivorCheck = async { owner.continueWork(SURVIVOR_SCOPE, survivorRequest.token, attempt = 0) }
            try {
                native.started.await()
                val completion = checkNotNull(state.signOutAndWipeActiveAccount())
                assertTrue(completion.native.localCleanup.completed)
                assertSame(native.marmot, state.marmotOrNull())
                assertTrue(state.runtimeGeneration > generation)
                owner.reconcile()

                assertNull(requests.read(WIPED_SCOPE))
                assertNull(owner.forAccount(WIPED))
                assertEquals(FriendsOnMarmotWorkResult.Finished, owner.continueWork(WIPED_SCOPE, wipedRequest.token, 0))
                assertSame(survivor, owner.forAccount(SURVIVING))
                val pending = survivorRequest.copy(phase = FriendsOnMarmotRequestPhase.Running)
                assertEquals(pending, requests.read(SURVIVOR_SCOPE))

                native.release.countDown()
                assertEquals(FriendsOnMarmotWorkResult.Finished, survivorCheck.await())
                assertEquals(FriendsOnMarmotPhase.Done, survivor.state.value.phase)
                assertEquals(listOf(READY_FOLLOW), survivor.state.value.readyIds)
                val completed = survivorRequest.copy(phase = FriendsOnMarmotRequestPhase.Done)
                assertEquals(completed, requests.read(SURVIVOR_SCOPE))
            } finally {
                native.release.countDown()
                survivorCheck.cancel()
            }
        }

    /** Removing the actual native runtime discards even disk-only requests. */
    @Test
    fun removingTheRuntimeRetiresDiscoveryReceipts() =
        runMainLooperTest {
            val state = appState(HeldDiscoveryRuntime(0uL).marmot)
            val owner = state.friendsOnMarmot
            requests.write(SURVIVOR_SCOPE, FriendsOnMarmotRequest.new())

            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, null)
            owner.reconcile()
            assertNull(requests.read(SURVIVOR_SCOPE))
            assertNull(owner.forAccount(SURVIVING))
        }

    /** Starts with both accounts signed in on the same runtime and the pending wipe account in view. */
    private fun appState(native: MarmotInterface) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(WIPED_ACCOUNT, SURVIVOR_ACCOUNT),
            activeAccountRef = WIPED,
            initialMarmotRuntime = AppMarmotRuntime("discovery-wipe", native),
        )

    /** Keeps Android Main callbacks moving while the test waits for native and WorkManager operations. */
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

    /** Holds the first availability page so the sibling's refresh must be admitted after the generation change. */
    private class HeldDiscoveryRuntime(
        private val checkedAt: ULong,
    ) {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        private val refreshed = AtomicBoolean()
        private val wiped = AtomicBoolean()
        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "signOutAndWipe" -> wipe(args?.firstOrNull())
                    "listAccounts" -> {
                        if (wiped.get()) listOf(SURVIVOR_ACCOUNT) else listOf(WIPED_ACCOUNT, SURVIVOR_ACCOUNT)
                    }
                    "followAvailabilityPage" -> page(args?.firstOrNull())
                    "followAvailabilityStatus" -> status(args?.firstOrNull())
                    "refreshFollowAvailability" -> refresh(args?.firstOrNull())
                    "signInAccount" -> Unit
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> null
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "accountUnreadSummary", "chatList" -> emptyList<Any>()
                    "toString" -> "HeldDiscoveryRuntime"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface

        /** Commits the destructive wipe to the fake runtime's authoritative account inventory. */
        private fun wipe(accountRef: Any?): WipeOutcomeFfi {
            assertEquals(WIPED, accountRef)
            wiped.set(true)
            return WipeOutcomeFfi(0u, emptyList(), 1u, emptyList(), LocalCleanupReportFfi(true, null), 0u, false)
        }

        /** Before the sibling refresh the cached follow still needs to be checked. */
        private fun page(accountId: Any?): FollowAvailabilityPageFfi {
            assertEquals(SURVIVOR_ACCOUNT.accountIdHex, accountId)
            started.complete(Unit)
            check(release.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
            val ready = refreshed.get()
            val state = if (ready) FollowAvailabilityStateFfi.READY else FollowAvailabilityStateFfi.UNKNOWN
            val row =
                FollowAvailabilityFfi(
                    READY_FOLLOW,
                    state,
                    checkedAt.takeIf { ready },
                    null,
                    null,
                    FollowAvailabilitySourceFfi.NETWORK,
                )
            return FollowAvailabilityPageFfi(listOf(row), null)
        }

        /** Describes the operation on the surviving account only. */
        private fun status(accountId: Any?): FollowAvailabilityRefreshStatusFfi {
            assertEquals(SURVIVOR_ACCOUNT.accountIdHex, accountId)
            val phase =
                if (refreshed.get()) {
                    FollowAvailabilityRefreshPhaseFfi.COMPLETE
                } else {
                    FollowAvailabilityRefreshPhaseFfi.IDLE
                }
            return FollowAvailabilityRefreshStatusFfi(null, phase, 0u, 0u, 0u, 0u, 0u, 0u, false)
        }

        /** The expected request is the only one that may reach native refresh. */
        private fun refresh(accountId: Any?): FollowAvailabilityRefreshStatusFfi {
            check(refreshed.compareAndSet(false, true))
            return status(accountId)
        }
    }

    private companion object {
        const val WIPED = "wiped-account"
        const val SURVIVING = "surviving-account"
        const val TIMEOUT_MILLIS = 20_000L
        val READY_FOLLOW = "e".repeat(64)
        val WIPED_ACCOUNT = StateRecords.accountSummary(label = WIPED, accountIdHex = "a".repeat(64))
        val SURVIVOR_ACCOUNT = StateRecords.accountSummary(label = SURVIVING, accountIdHex = "b".repeat(64))
        val WIPED_SCOPE = sha256Hex("follow-availability\u0000$WIPED\u0000${WIPED_ACCOUNT.accountIdHex}")
        val SURVIVOR_SCOPE = sha256Hex("follow-availability\u0000$SURVIVING\u0000${SURVIVOR_ACCOUNT.accountIdHex}")
    }
}
