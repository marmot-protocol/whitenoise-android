package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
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
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.overrideSharedPreferences
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotPhase
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequest
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequestPhase
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequests
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotWorkResult
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotWorker
import dev.ipf.whitenoise.android.ui.chats.newchat.followAvailabilityFingerprint
import dev.ipf.whitenoise.android.ui.onboarding.setup.markPendingForAccount
import dev.ipf.whitenoise.android.ui.onboarding.setup.markReadFailedForAccount
import dev.ipf.whitenoise.android.ui.onboarding.setup.markReadyForAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
            val survivorCheck = async { owner.continueWork(SURVIVOR_SCOPE, survivorRequest.token) }
            try {
                native.started.await()
                val completion = checkNotNull(state.signOutAndWipeActiveAccount())
                assertTrue(completion.native.localCleanup.completed)
                assertSame(native.marmot, state.marmotOrNull())
                assertTrue(state.runtimeGeneration > generation)
                owner.reconcile()

                assertNull(requests.read(WIPED_SCOPE))
                assertNull(owner.forAccount(WIPED))
                assertEquals(FriendsOnMarmotWorkResult.Finished, owner.continueWork(WIPED_SCOPE, wipedRequest.token))
                assertSame(survivor, owner.forAccount(SURVIVING))
                val pending = survivorRequest.copy(phase = FriendsOnMarmotRequestPhase.Running)
                assertEquals(pending, requests.read(SURVIVOR_SCOPE))

                native.release.countDown()
                assertEquals(FriendsOnMarmotWorkResult.Finished, survivorCheck.await())
                assertEquals(FriendsOnMarmotPhase.Done, survivor.state.value.phase)
                assertEquals(listOf(READY_FOLLOW), survivor.state.value.readyIds)
                val completed =
                    survivorRequest.copy(
                        phase = FriendsOnMarmotRequestPhase.Done,
                        unansweredFingerprint = emptyList<String>().followAvailabilityFingerprint(),
                    )
                assertEquals(completed, requests.read(SURVIVOR_SCOPE))
            } finally {
                native.release.countDown()
                survivorCheck.cancel()
            }
        }

    /** Disk acknowledgement can fail after memory changes. Native wipe and scoped cancellation must still complete. */
    @Test
    fun wipeContinuesAfterAFailedReceiptRemovalAndReconcilesTheDisk() =
        runMainLooperTest {
            val prefs = InMemorySharedPreferences()
            val wrapped = context.overrideSharedPreferences("friends_on_marmot_requests") { prefs }
            val receipts = FriendsOnMarmotRequests(wrapped)
            val request = FriendsOnMarmotRequest.new()
            val sibling = FriendsOnMarmotRequest.new()
            receipts.write(WIPED_SCOPE, request)
            receipts.write(SURVIVOR_SCOPE, sibling)
            val manager = WorkManager.getInstance(context)
            FriendsOnMarmotWorker.enqueue(manager, WIPED_SCOPE, request.token)
            FriendsOnMarmotWorker.enqueue(manager, SURVIVOR_SCOPE, sibling.token)
            val wipedWork = workInfo(manager, WIPED_SCOPE, request)
            val survivingWork = workInfo(manager, SURVIVOR_SCOPE, sibling)
            assertEquals(WorkInfo.State.ENQUEUED, wipedWork.state)
            assertEquals(WorkInfo.State.ENQUEUED, survivingWork.state)

            val state = appState(HeldDiscoveryRuntime(0uL).marmot, wrapped)
            prefs.failNextCommit = true
            val completion = checkNotNull(state.signOutAndWipeActiveAccount())
            assertTrue(completion.native.localCleanup.completed)
            assertEquals(1, prefs.failedCommitCalls)
            // Wipe prunes finished work after cancelling the departing account's queued work.
            assertNull(manager.getWorkInfoById(wipedWork.id).get())
            assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(survivingWork.id).get()?.state)

            state.friendsOnMarmot.reconcile()
            prefs.restart()
            assertNull(receipts.read(WIPED_SCOPE))
            assertEquals(sibling, receipts.read(SURVIVOR_SCOPE))
        }

    /** The successful refresh must clean a cold terminal receipt once it proves the account was unlinked. */
    @Test
    fun coldUnlinkRetiresAReceiptOnlyAfterAcceptingTheAuthoritativeInventory() =
        runMainLooperTest {
            val completed = FriendsOnMarmotRequest.new().copy(phase = FriendsOnMarmotRequestPhase.Done)
            val sibling = FriendsOnMarmotRequest.new()
            requests.write(WIPED_SCOPE, completed)
            requests.write(SURVIVOR_SCOPE, sibling)
            val unlinked = listOf(WIPED_ACCOUNT.copy(unlinked = true), SURVIVOR_ACCOUNT)
            val native = HeldDiscoveryRuntime(0uL, initialAccounts = unlinked)
            val state = appState(native.marmot)
            state.accountListLoaded = false
            state.friendsOnMarmot.reconcile()
            assertEquals(completed, requests.read(WIPED_SCOPE))

            state.refreshAccounts()
            while (requests.read(WIPED_SCOPE) != null) delay(1)
            assertNull(state.friendsOnMarmot.forAccount(WIPED))
            assertEquals(sibling, requests.read(SURVIVOR_SCOPE))
        }

    /** Confirmed incomplete setup defers a queued Worker until the same receipt can complete. */
    @Test
    fun pendingSetupDefersAWorkerUntilTheSameReceiptCanComplete() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest.new()
            requests.write(SURVIVOR_SCOPE, request)
            val native = HeldDiscoveryRuntime(request.startedAt.toULong())
            native.release.countDown()
            val state = appState(native.marmot)
            state.network.hasActiveNetworkSnapshot = true
            val owner = state.friendsOnMarmot
            checkNotNull(owner.forAccount(SURVIVING))

            state.accountSetup.markPendingForAccount(SURVIVOR_ACCOUNT.accountIdHex)

            assertEquals(FriendsOnMarmotWorkResult.Retry, owner.continueWork(SURVIVOR_SCOPE, request.token))
            assertNull(owner.forAccount(SURVIVING))
            assertEquals(request, requests.read(SURVIVOR_SCOPE))
            assertFalse(native.started.isCompleted)

            state.accountSetup.markReadyForAccount(SURVIVOR_ACCOUNT.accountIdHex)
            assertEquals(FriendsOnMarmotWorkResult.Finished, owner.continueWork(SURVIVOR_SCOPE, request.token))
            assertEquals(
                request.copy(
                    phase = FriendsOnMarmotRequestPhase.Done,
                    unansweredFingerprint = emptyList<String>().followAvailabilityFingerprint(),
                ),
                requests.read(SURVIVOR_SCOPE),
            )
            assertEquals(listOf(READY_FOLLOW), checkNotNull(owner.forAccount(SURVIVING)).state.value.readyIds)
        }

    /** A cold worker keeps its pending receipt until a successful setup reread lets the same token proceed. */
    @Test
    fun coldWorkerRecoversFromUnreadOnboardingWithoutReplacingItsReceipt() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest.new()
            requests.write(SURVIVOR_SCOPE, request)
            val native = HeldDiscoveryRuntime(request.startedAt.toULong())
            native.failOnboardingRead.set(true)
            native.release.countDown()
            val state = appState(native.marmot)
            state.network.hasActiveNetworkSnapshot = true
            state.refreshAccounts()
            val owner = state.friendsOnMarmot

            assertNull(owner.forAccount(SURVIVING))
            assertEquals(FriendsOnMarmotWorkResult.Retry, owner.continueWork(SURVIVOR_SCOPE, request.token))
            assertEquals(request.copy(recoveryFailures = 1), FriendsOnMarmotRequests(context).read(SURVIVOR_SCOPE))
            assertFalse(native.started.isCompleted)

            native.failOnboardingRead.set(false)
            assertEquals(FriendsOnMarmotWorkResult.Finished, owner.continueWork(SURVIVOR_SCOPE, request.token))
            assertEquals(
                request.copy(
                    phase = FriendsOnMarmotRequestPhase.Done,
                    unansweredFingerprint = emptyList<String>().followAvailabilityFingerprint(),
                ),
                requests.read(SURVIVOR_SCOPE),
            )
            val recovered = checkNotNull(owner.forAccount(SURVIVING))
            assertEquals(listOf(READY_FOLLOW), recovered.state.value.readyIds)
        }

    /** Losing setup authority during a page leaves the running receipt pending without new reads or publication. */
    @Test
    fun workerReturnsRetryWhenSetupBecomesUnreadDuringAnAdmittedPage() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest.new()
            requests.write(SURVIVOR_SCOPE, request)
            val native = HeldDiscoveryRuntime(request.startedAt.toULong())
            val state = appState(native.marmot)
            state.network.hasActiveNetworkSnapshot = true
            val owner = state.friendsOnMarmot
            val discovery = checkNotNull(owner.forAccount(SURVIVING))
            val running = async { owner.continueWork(SURVIVOR_SCOPE, request.token) }
            try {
                native.started.await()
                state.accountSetup.markReadFailedForAccount(SURVIVOR_ACCOUNT.accountIdHex)
                owner.reconcile()
                assertNull(owner.forAccount(SURVIVING))
                native.release.countDown()

                assertEquals(FriendsOnMarmotWorkResult.Retry, running.await())
                assertEquals(request.copy(phase = FriendsOnMarmotRequestPhase.Running), requests.read(SURVIVOR_SCOPE))
                assertEquals(0, native.statusReads.get())
                assertFalse(discovery.state.value.loaded)
            } finally {
                native.release.countDown()
                running.cancel()
            }
        }

    /** Pending setup cancels the exact refresh and lets its Worker resume the same receipt. */
    @Test
    fun workerReturnsRetryAndCancelsTheRefreshWhenSetupBecomesPending() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest.new()
            requests.write(SURVIVOR_SCOPE, request)
            val native = HeldDiscoveryRuntime(request.startedAt.toULong())
            native.release.countDown()
            native.holdRefresh.set(true)
            val state = appState(native.marmot)
            state.network.hasActiveNetworkSnapshot = true
            val owner = state.friendsOnMarmot
            val discovery = checkNotNull(owner.forAccount(SURVIVING))
            val running = async { owner.continueWork(SURVIVOR_SCOPE, request.token) }
            try {
                native.refreshStarted.await()
                state.accountSetup.markPendingForAccount(SURVIVOR_ACCOUNT.accountIdHex)
                owner.reconcile()
                assertNull(owner.forAccount(SURVIVING))

                assertEquals(FriendsOnMarmotWorkResult.Retry, running.await())
                val pending = request.copy(phase = FriendsOnMarmotRequestPhase.Running)
                assertEquals(pending, requests.read(SURVIVOR_SCOPE))
                assertEquals(REFRESH_OPERATION_ID, native.cancelledOperation.await())
                assertEquals(emptyList<String>(), discovery.state.value.readyIds)

                state.accountSetup.markReadyForAccount(SURVIVOR_ACCOUNT.accountIdHex)
                assertEquals(FriendsOnMarmotWorkResult.Finished, owner.continueWork(SURVIVOR_SCOPE, request.token))
                assertEquals(
                    request.copy(
                        phase = FriendsOnMarmotRequestPhase.Done,
                        unansweredFingerprint = emptyList<String>().followAvailabilityFingerprint(),
                    ),
                    requests.read(SURVIVOR_SCOPE),
                )
                assertEquals(listOf(READY_FOLLOW), discovery.state.value.readyIds)
            } finally {
                native.refreshRelease.countDown()
                running.cancel()
            }
        }

    /** Setup recovery during final receipt I/O keeps the unfinished visit pending under the same token. */
    @Test
    fun recoveredSetupDoesNotRecordAnUnpublishedResultAsTerminal() =
        runMainLooperTest {
            val preferences = InMemorySharedPreferences()
            val finishReadStarted = CompletableDeferred<Unit>()
            val finishReadRelease = CountDownLatch(1)
            val receiptReads = AtomicInteger()
            val wrapped =
                context.overrideSharedPreferences("friends_on_marmot_requests") {
                    object : SharedPreferences by preferences {
                        override fun getString(
                            key: String?,
                            defValue: String?,
                        ): String? {
                            if (key == SURVIVOR_SCOPE && receiptReads.incrementAndGet() == 2) {
                                finishReadStarted.complete(Unit)
                                check(finishReadRelease.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                            }
                            return preferences.getString(key, defValue)
                        }
                    }
                }
            val receipts = FriendsOnMarmotRequests(wrapped)
            val request = FriendsOnMarmotRequest.new()
            receipts.write(SURVIVOR_SCOPE, request)
            val native = HeldDiscoveryRuntime(request.startedAt.toULong())
            val state = appState(native.marmot, wrapped)
            state.network.hasActiveNetworkSnapshot = true
            val running = async { state.friendsOnMarmot.continueWork(SURVIVOR_SCOPE, request.token) }
            try {
                native.started.await()
                state.accountSetup.markReadFailedForAccount(SURVIVING)
                native.release.countDown()
                finishReadStarted.await()
                state.accountSetup.markReadyForAccount(SURVIVING)
                finishReadRelease.countDown()

                assertEquals(FriendsOnMarmotWorkResult.Retry, running.await())
                val pending = request.copy(phase = FriendsOnMarmotRequestPhase.Running)
                assertEquals(pending, receipts.read(SURVIVOR_SCOPE))
            } finally {
                native.release.countDown()
                finishReadRelease.countDown()
                running.cancel()
            }
        }

    /** A setup read superseded by an inventory refresh cannot grant discovery access through the setup cache. */
    @Test
    fun supersededSetupReadPreservesTheReceiptAndLeavesEligibilityUnresolved() =
        runMainLooperTest {
            val request = FriendsOnMarmotRequest.new()
            requests.write(SURVIVOR_SCOPE, request)
            val native = HeldDiscoveryRuntime(request.startedAt.toULong())
            native.holdOnboardingRead.set(true)
            native.release.countDown()
            val state = appState(native.marmot)
            state.accountSetup.markReadFailedForAccount(SURVIVOR_ACCOUNT.accountIdHex)
            val owner = state.friendsOnMarmot
            val running = async { owner.continueWork(SURVIVOR_SCOPE, request.token) }
            try {
                native.onboardingStarted.await()
                state.accountListLifetime.advance()
                native.onboardingRelease.countDown()

                assertEquals(FriendsOnMarmotWorkResult.Retry, running.await())
                assertNull(owner.forAccount(SURVIVING))
                assertEquals(request, requests.read(SURVIVOR_SCOPE))
                assertFalse(native.started.isCompleted)
            } finally {
                native.onboardingRelease.countDown()
                running.cancel()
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
    private fun appState(
        native: MarmotInterface,
        appContext: Context = context,
    ) = WhiteNoiseAppState(
        context = appContext,
        draftStore = DraftStore.forContext(appContext),
        accountIdHexResolver = { null },
        accounts = listOf(WIPED_ACCOUNT, SURVIVOR_ACCOUNT),
        activeAccountRef = WIPED,
        initialMarmotRuntime = AppMarmotRuntime("discovery-wipe", native),
    )

    /** Finds the original work row so post-wipe assertions can check its exact ID. */
    private fun workInfo(
        manager: WorkManager,
        scope: String,
        request: FriendsOnMarmotRequest,
    ) = manager
        .getWorkInfosForUniqueWork(FriendsOnMarmotWorker.workName(scope, request.token))
        .get()
        .single()

    /** Holds the first availability page so the sibling's refresh must be admitted after the generation change. */
    private class HeldDiscoveryRuntime(
        private val checkedAt: ULong,
        private val initialAccounts: List<AccountSummaryFfi> = listOf(WIPED_ACCOUNT, SURVIVOR_ACCOUNT),
    ) {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val failOnboardingRead = AtomicBoolean()
        val holdOnboardingRead = AtomicBoolean()
        val onboardingStarted = CompletableDeferred<Unit>()
        val onboardingRelease = CountDownLatch(1)
        val statusReads = AtomicInteger()
        val holdRefresh = AtomicBoolean()
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshRelease = CountDownLatch(1)
        val cancelledOperation = CompletableDeferred<ULong>()
        private val refreshing = AtomicBoolean()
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
                        if (wiped.get()) listOf(SURVIVOR_ACCOUNT) else initialAccounts
                    }
                    "followAvailabilityPage" -> page(args?.firstOrNull())
                    "followAvailabilityStatus" -> {
                        statusReads.incrementAndGet()
                        status(args?.firstOrNull())
                    }
                    "refreshFollowAvailability" -> refresh(args?.firstOrNull())
                    "cancelFollowAvailability" -> cancelRefresh(args?.firstOrNull(), args?.getOrNull(1))
                    "signInAccount" -> Unit
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> {
                        if (args?.firstOrNull() == SURVIVING) {
                            check(!failOnboardingRead.get())
                            if (holdOnboardingRead.get()) {
                                onboardingStarted.complete(Unit)
                                check(onboardingRelease.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                            }
                        }
                        null
                    }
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
                when {
                    refreshing.get() -> FollowAvailabilityRefreshPhaseFfi.RUNNING
                    refreshed.get() -> FollowAvailabilityRefreshPhaseFfi.COMPLETE
                    else -> FollowAvailabilityRefreshPhaseFfi.IDLE
                }
            val operation = REFRESH_OPERATION_ID.takeIf { refreshing.get() }
            return FollowAvailabilityRefreshStatusFfi(operation, phase, 0u, 0u, 0u, 0u, 0u, 0u, false)
        }

        /** Holds only the old refresh. The next authorized attempt may finish. */
        private fun refresh(accountId: Any?): FollowAvailabilityRefreshStatusFfi {
            assertEquals(SURVIVOR_ACCOUNT.accountIdHex, accountId)
            if (holdRefresh.compareAndSet(true, false)) {
                refreshing.set(true)
                refreshStarted.complete(Unit)
                check(refreshRelease.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                refreshing.set(false)
            } else {
                check(refreshed.compareAndSet(false, true))
            }
            return status(accountId)
        }

        /** Accepts cancellation only on the originally admitted account and operation. */
        private fun cancelRefresh(
            accountId: Any?,
            operationId: Any?,
        ): Boolean {
            assertEquals(SURVIVOR_ACCOUNT.accountIdHex, accountId)
            val operation = (operationId as Long).toULong()
            assertEquals(REFRESH_OPERATION_ID, operation)
            check(cancelledOperation.complete(operation))
            refreshRelease.countDown()
            return true
        }
    }

    private companion object {
        const val WIPED = "wiped-account"
        const val SURVIVING = "surviving-account"
        const val TIMEOUT_MILLIS = 20_000L
        const val REFRESH_OPERATION_ID = 7uL
        val READY_FOLLOW = "e".repeat(64)
        val WIPED_ACCOUNT = StateRecords.accountSummary(label = WIPED, accountIdHex = "a".repeat(64))
        val SURVIVOR_ACCOUNT = StateRecords.accountSummary(label = SURVIVING, accountIdHex = "b".repeat(64))
        val WIPED_SCOPE = sha256Hex("follow-availability\u0000$WIPED\u0000${WIPED_ACCOUNT.accountIdHex}")
        val SURVIVOR_SCOPE = sha256Hex("follow-availability\u0000$SURVIVING\u0000${SURVIVOR_ACCOUNT.accountIdHex}")
    }
}
