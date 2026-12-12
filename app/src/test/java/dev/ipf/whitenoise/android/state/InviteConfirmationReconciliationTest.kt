package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OLD_WELCOME
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.chatListRow
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.group
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.memberRoster
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.memberSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises native Join results and independently delivered confirmation snapshots (#2567). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class InviteConfirmationReconciliationTest {
    private val owners = InviteAcceptanceOwnerFixtures()

    @After
    fun release() = owners.release()

    @Test
    fun delayedPendingSnapshotAfterSuccessfulJoinStaysAccepted() =
        runTest {
            val controller = owners.controller(appState(), { _, _ -> accepted() })
            assertTrue(controller.acceptInvite(notify = false))
            controller.applyGroupStateForTest(pending().copy(name = "Updated title"))
            controller.retryMembers()
            assertFalse(controller.group.pendingConfirmation)
            assertEquals("Updated title", controller.group.name)
            assertTrue(controller.canSendMessages)
        }

    @Test
    fun pendingSnapshotDuringNativeJoinKeepsOptimismAndSettlesSuccess() =
        runTest {
            val (controller, acceptance, release) = startHeldAccept()
            controller.applyGroupStateForTest(pending().copy(name = "New metadata"))
            assertFalse(controller.group.pendingConfirmation)
            release.complete(Unit)
            assertTrue(acceptance.await())
            assertFalse(controller.group.pendingConfirmation)
            assertEquals("New metadata", controller.group.name)
        }

    @Test
    fun failedJoinAfterSnapshotAndRosterRestoresPendingWithoutLosingMetadata() =
        runTest {
            val (controller, acceptance, release) = startHeldAccept { error("permanent test failure") }
            controller.applyGroupStateForTest(pending().copy(name = "New metadata"))
            controller.retryMembers()
            assertFalse(controller.group.pendingConfirmation)
            release.complete(Unit)
            assertFalse(acceptance.await())
            assertTrue(controller.group.pendingConfirmation)
            assertEquals("New metadata", controller.group.name)
        }

    @Test
    fun cancellationAfterCanonicalAcceptanceDoesNotRestoreInvite() =
        runTest {
            val (controller, acceptance, _) = startHeldAccept()
            controller.applyGroupStateForTest(accepted())
            acceptance.cancelAndJoin()
            controller.applyGroupStateForTest(pending())
            assertFalse(controller.group.pendingConfirmation)
        }

    @Test
    fun sameWelcomeMetadataDuringBackoffStillRetriesAndConfirms() =
        runTest {
            var attempts = 0
            val controller =
                owners.controller(appState(), { _, _ ->
                    if (++attempts == 1) throw MarmotKitException.RuntimeBusy()
                    accepted()
                })
            val acceptance = async { controller.acceptInvite(notify = false) }
            runCurrent()
            assertEquals(1, attempts)
            controller.applyGroupStateForTest(pending().copy(name = "Refreshed during retry"))
            advanceTimeBy(IDEMPOTENT_RUNTIME_MUTATION_RETRY_BACKOFF_MS)
            runCurrent()
            assertTrue(acceptance.await())
            assertEquals(2, attempts)
            assertFalse(controller.group.pendingConfirmation)
            assertEquals("Refreshed during retry", controller.group.name)
        }

    @Test
    fun freezeDuringJoinInvalidatesItsSuccessfulResult() =
        runTest {
            val (controller, acceptance, release) = startHeldAccept()
            controller.applyGroupStateForTest(pending().copy(unrecoverable = true))
            release.complete(Unit)
            assertFalse(acceptance.await())
            assertTrue(controller.group.unrecoverable)
        }

    @Test
    fun conflictingPendingRowResolvesAcceptedGroupWithoutJoiningAgain() =
        runTest { assertConflictingProjectionResolution(rowPending = true, canonical = accepted()) }

    @Test
    fun conflictingAcceptedRowPreservesGenuinePendingInvite() =
        runTest {
            assertConflictingProjectionResolution(rowPending = false, canonical = pending())
        }

    @Test
    fun failedConflictReadRetriesWithoutUsingRosterAsConfirmation() =
        runTest {
            var available = false
            var closed = 0
            val controller =
                conflictController(rowPending = true, canonical = accepted()) {
                    countingHandle({ closed += 1 }) {
                        check(available) { "unavailable" }
                        accepted()
                    }
                }
            controller.retryInviteAcceptanceAuthority()
            assertTrue(controller.inviteAcceptanceResolutionPending)
            assertFalse(controller.canSendMessages)
            assertEquals(GroupRosterLoadState.FAILED, controller.memberRosterState)
            assertEquals(GroupRosterLoadState.FAILED, controller.inviteAcceptanceResolutionState)
            assertEquals(1, closed)
            available = true
            controller.retryInviteAcceptanceAuthority()
            assertFalse(controller.inviteAcceptanceResolutionPending)
            assertFalse(controller.group.pendingConfirmation)
            assertEquals(2, closed)
        }

    @Test
    fun conflictingRowsRemainIdentifiableAndTerminalRowsWin() {
        for (rowPending in listOf(false, true)) {
            val canonical = group(pending = !rowPending, welcome = OLD_WELCOME)
            val item = chatListItemFromProjection(chatListRow(pending = rowPending), group = canonical)
            assertTrue(item.checkingInvitation)
            assertEquals(rowPending, item.group.pendingConfirmation)
            assertFalse(item.copy(group = item.group.copy(unrecoverable = true)).checkingInvitation)
        }
    }

    @Test
    fun terminalRowPresentationWinsBeforeTheGroupRecordArrives() {
        val ordinary = chatListRow(pending = false)
        val disbanded = ordinary.copy(lifecycleState = GroupLifecycleStateFfi.DISBANDED)
        for (row in listOf(ordinary.copy(disbanding = true), disbanded)) {
            val item = chatListItemFromProjection(row, group = pending())
            assertTrue(item.inviteConfirmationUnresolved)
            assertFalse(item.group.disbanded)
            assertFalse(item.checkingInvitation)
        }
    }

    @Test
    fun overlappingResolutionRequestsDoNotReplaceTheAuthorityRead() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var reads = 0
            var closed = 0
            val controller =
                conflictController {
                    reads += 1
                    release.await()
                    countingHandle({ closed += 1 }) { pending() }
                }
            val first = async { controller.retryInviteAcceptanceAuthority() }
            runCurrent()
            controller.retryMembers()
            val duplicate = async { controller.retryInviteAcceptanceAuthority() }
            runCurrent()
            assertEquals(1, reads)
            assertTrue(controller.inviteAcceptanceResolutionPending)
            assertEquals(GroupRosterLoadState.LOADING, controller.inviteAcceptanceResolutionState)
            release.complete(Unit)
            first.await()
            duplicate.await()
            assertEquals(1, reads)
            assertEquals(1, closed)
            assertFalse(controller.inviteAcceptanceResolutionPending)
            assertTrue(controller.group.pendingConfirmation)
        }

    @Test
    fun cancelledConflictReadCanResolveOnReturn() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var available = false
            val controller =
                conflictController {
                    if (!available) release.await()
                    ScriptedConversationGroupStateSubscription(pending())
                }
            val read = async { controller.retryInviteAcceptanceAuthority() }
            runCurrent()
            read.cancelAndJoin()
            assertTrue(controller.inviteAcceptanceResolutionPending)
            assertEquals(GroupRosterLoadState.FAILED, controller.inviteAcceptanceResolutionState)
            assertFalse(controller.acceptInvite(notify = false))
            assertFalse(controller.declineInviteWithConsent(null))
            available = true
            controller.retryInviteAcceptanceAuthority()
            assertFalse(controller.inviteAcceptanceResolutionPending)
            assertTrue(controller.group.pendingConfirmation)
        }

    @Test
    fun terminalUpdateSupersedesHeldAuthorityRead() =
        runTest {
            val (controller, read, release) = startHeldAuthorityRead()
            controller.applyGroupStateForTest(accepted().copy(disbanded = true))
            release.complete(Unit)
            read.await()
            assertTrue(controller.group.disbanded)
            assertFalse(controller.group.pendingConfirmation)
            assertFalse(controller.inviteAcceptanceResolutionPending)
        }

    @Test
    fun acceptedUpdateDuringConflictReadStillLoadsFreshMembers() =
        runTest {
            var rosterReads = 0
            val (controller, read, release) =
                startHeldAuthorityRead(cold = true) { memberRoster().also { rosterReads += 1 } }
            controller.applyGroupStateForTest(accepted().copy(name = "New native title"))
            release.complete(Unit)
            read.await()
            assertEquals(1, rosterReads)
            assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
            assertEquals("New native title", controller.group.name)
            assertFalse(controller.group.pendingConfirmation)
            assertTrue(controller.canSendMessages)
        }

    @Test
    fun metadataDuringColdRosterReadRetriesOnce() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var rosterReads = 0
            val controller =
                conflictController(canonical = accepted(), cold = true, roster = {
                    if (++rosterReads == 1) release.await()
                    memberRoster()
                })
            val read = async { controller.retryMembers() }
            runCurrent()
            controller.applyGroupStateForTest(accepted().copy(name = "New metadata"))
            release.complete(Unit)
            read.await()
            assertEquals(2, rosterReads)
            assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
            assertEquals("New metadata", controller.group.name)
            assertTrue(controller.canSendMessages)
        }

    @Test
    fun rosterPublicationCompletesWhileSubscriptionMaintenanceHoldsItsLock() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val releaseRoster = CompletableDeferred<Unit>()
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val controller =
                conflictController(canonical = accepted(), cold = true, roster = {
                    started.complete(Unit)
                    releaseRoster.await()
                    memberRoster()
                })
            val read = async(Dispatchers.Default) { controller.retryMembers() }
            started.await()
            val maintenance =
                Thread {
                    synchronized(controller.liveSubscriptionLock) {
                        lockHeld.countDown()
                        releaseLock.await(5, TimeUnit.SECONDS)
                    }
                }.apply { isDaemon = true }.also(Thread::start)
            val completedWhileLockHeld =
                try {
                    withContext(Dispatchers.IO) { assertTrue(lockHeld.await(5, TimeUnit.SECONDS)) }
                    releaseRoster.complete(Unit)
                    withContext(Dispatchers.Default) { withTimeoutOrNull(2_000) { read.await() } } != null
                } finally {
                    releaseLock.countDown()
                    withContext(Dispatchers.IO) { maintenance.join(5_000) }
                }
            read.await()
            assertTrue("Roster publication waited for the subscription lock", completedWhileLockHeld)
            assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
            assertTrue(controller.canSendMessages)
        }

    @Test
    fun repeatedMetadataChangesBoundColdRosterRetries() =
        runTest {
            var rosterReads = 0
            lateinit var controller: ConversationController
            controller =
                conflictController(canonical = accepted(), cold = true, roster = {
                    rosterReads += 1
                    controller.applyGroupStateForTest(accepted().copy(name = "Metadata $rosterReads"))
                    memberRoster()
                })
            controller.retryMembers()
            assertEquals(2, rosterReads)
            assertEquals(GroupRosterLoadState.FAILED, controller.memberRosterState)
            assertEquals("Metadata 2", controller.group.name)
            assertFalse(controller.canSendMessages)
        }

    @Test
    fun missingWelcomeIdentityWaitsForLaterCanonicalState() {
        val authority = InviteConfirmationAuthority(accepted().copy(viaWelcomeMessageIdHex = null))
        authority.reconcile(accepted().copy(viaWelcomeMessageIdHex = null))
        assertTrue(authority.reconcile(pending().copy(viaWelcomeMessageIdHex = null)).pendingConfirmation)
    }

    private suspend fun TestScope.startHeldAccept(
        onRelease: () -> AppGroupRecordFfi = { accepted() },
    ): Triple<ConversationController, Deferred<Boolean>, CompletableDeferred<Unit>> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller =
            owners.controller(appState(), { _, _ ->
                started.complete(Unit)
                release.await()
                onRelease()
            })
        val acceptance = async { controller.acceptInvite(notify = false) }
        started.await()
        return Triple(controller, acceptance, release)
    }

    private suspend fun TestScope.startHeldAuthorityRead(
        cold: Boolean = false,
        roster: suspend () -> GroupRosterFfi = { memberRoster() },
    ): Triple<ConversationController, Deferred<Unit>, CompletableDeferred<Unit>> {
        val release = CompletableDeferred<Unit>()
        val controller =
            conflictController(cold = cold, roster = roster) {
                release.await()
                ScriptedConversationGroupStateSubscription(pending())
            }
        val read = async { controller.retryInviteAcceptanceAuthority() }
        runCurrent()
        return Triple(controller, read, release)
    }

    private fun countingHandle(
        onClose: () -> Unit,
        snapshot: () -> AppGroupRecordFfi,
    ) = object : ConversationGroupStateSubscriptionHandle {
        override fun snapshot() = snapshot()

        override suspend fun next(): AppGroupRecordFfi? = null

        override fun close() = onClose()
    }

    private suspend fun assertConflictingProjectionResolution(
        rowPending: Boolean,
        canonical: AppGroupRecordFfi,
    ) {
        val item = chatListItemFromProjection(chatListRow(pending = rowPending), group = canonical)
        assertTrue(item.inviteConfirmationUnresolved)
        val controller =
            conflictController(rowPending, canonical) { ScriptedConversationGroupStateSubscription(canonical) }
        assertTrue(controller.inviteAcceptanceResolutionPending)
        assertFalse(controller.group.pendingConfirmation)
        assertFalse(controller.canSendMessages)
        assertFalse(controller.acceptInvite(notify = false))
        assertFalse(controller.declineInviteWithConsent(null))
        controller.retryInviteAcceptanceAuthority()
        assertFalse(controller.inviteAcceptanceResolutionPending)
        assertEquals(GroupRosterLoadState.READY, controller.inviteAcceptanceResolutionState)
        assertEquals(canonical.pendingConfirmation, controller.group.pendingConfirmation)
    }

    private fun conflictController(
        rowPending: Boolean = false,
        canonical: AppGroupRecordFfi = pending(),
        cold: Boolean = false,
        roster: suspend () -> GroupRosterFfi = { memberRoster() },
        open: suspend () -> ConversationGroupStateSubscriptionHandle = { error("unexpected canonical read") },
    ): ConversationController {
        val item = chatListItemFromProjection(chatListRow(pending = rowPending), group = canonical)
        val app = appState()
        app.liveSubscriptionOverrides.conversation =
            ConversationLiveSubscriptions({ _, _, _ -> error("unexpected timeline") }, { _, _ -> open() })
        return owners.track(
            ConversationController(
                appState = app,
                initialGroup = item.group,
                initialMemberSnapshot = if (cold) null else memberSnapshot(),
                initialChatListRow = item.projection,
                initialInviteConfirmationUnresolved = item.inviteConfirmationUnresolved,
                inviteAcceptor = { _, _ -> error("unexpected Join") },
                groupRosterReader = { _, _ -> roster() },
            ),
        )
    }

    private fun pending() = group(pending = true, welcome = OLD_WELCOME)

    private fun accepted() = group(pending = false, welcome = OLD_WELCOME)
}
