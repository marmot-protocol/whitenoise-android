package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanSourceFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.AppInviteTreeModeFfi
import dev.ipf.whitenoise.android.ui.group.LARGE_GROUP_INVITE_WARNING_THRESHOLD
import dev.ipf.whitenoise.android.ui.group.addMembersPendingInviteIds
import dev.ipf.whitenoise.android.ui.group.largeGroupInviteProjection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Lifecycle, active-only polling, backoff retry, local 24h expiry, and warning-projection tests for invite plans. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupInvitePlansLifecycleTest {
    /** Polling reads only while an active plan exists and stays completely idle with no active plans. */
    @Test
    fun pollWhileActivePollsOnlyWhenAnActivePlanExists() =
        runTest {
            val reads = AtomicInteger()
            var currentPlans: List<AppInvitePlanFfi> = emptyList()
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = {
                        reads.incrementAndGet()
                        currentPlans
                    },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { true },
                )
            val poller = launch { holder.pollWhileActive(POLL_MS) }
            advanceTimeBy(POLL_MS * 10)
            runCurrent()
            assertEquals("idle group must not poll", 0, reads.get())

            currentPlans = listOf(activePlan("p-run", ALICE))
            holder.refresh()
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(1, reads.get())
            assertTrue(holder.presentation.hasActivePlan)

            advanceTimeBy(POLL_MS)
            runCurrent()
            assertEquals(2, reads.get())

            currentPlans = emptyList()
            advanceTimeBy(POLL_MS)
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(3, reads.get())
            assertFalse(holder.presentation.hasActivePlan)

            advanceTimeBy(POLL_MS * 10)
            runCurrent()
            assertEquals("polling stops once active plans finish", 3, reads.get())
            poller.cancel()
        }

    /** Failed initial reads retry with exponential backoff, then stop polling once an empty read succeeds. */
    @Test
    fun pollWhileActiveRetriesFailedInitialReadWithBackoffThenStopsOnceEmptyReadSucceeds() =
        runTest {
            val reads = AtomicInteger()
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = {
                        if (reads.incrementAndGet() <= 2) error("transient native error")
                        emptyList()
                    },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { true },
                )
            val poller = launch { holder.pollWhileActive(POLL_MS, initialRetryBaseMs = 2_000L, maxRetryMs = 8_000L) }
            holder.refresh()
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(1, reads.get())

            advanceTimeBy(2_000L)
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals("first retry after 2s backoff", 2, reads.get())

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals("second retry backs off to 4s", 2, reads.get())

            advanceTimeBy(2_000L)
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals("second retry succeeds at 4s", 3, reads.get())

            advanceTimeBy(POLL_MS * 10)
            runCurrent()
            assertEquals("successful empty read stops polling", 3, reads.get())
            poller.cancel()
        }

    /** Finished failure cards expire locally once their 24-hour window elapses without polling native storage. */
    @Test
    fun expireFinishedCardsDropsExpiredCardsLocallyWithoutReadingNative() =
        runTest {
            val reads = AtomicInteger()
            var clock = NOW
            val finished =
                plan(
                    id = "p-expiring",
                    status = AppInvitePlanStatusFfi.FAILED,
                    updatedAtMs = NOW - FINISHED_PLAN_VISIBLE_MS + 10_000L,
                    members =
                        listOf(
                            member(
                                0u,
                                ALICE,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NoUsableRelay),
                            ),
                        ),
                )
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = {
                        reads.incrementAndGet()
                        listOf(finished)
                    },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, clock) { it } },
                    owns = { true },
                    clockMillis = { clock },
                )
            val expirer = launch { holder.expireFinishedCards() }
            holder.refresh()
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(1, reads.get())
            assertEquals(1, holder.presentation.cards.size)

            clock += 10_001L
            advanceTimeBy(10_001L)
            runCurrent()
            assertTrue("finished card drops locally after 24h", holder.presentation.cards.isEmpty())
            assertEquals("expiry performs zero extra native reads", 1, reads.get())
            expirer.cancel()
        }

    /** Losing ownership wakes pollWhileActive and expireFinishedCards so both exit immediately. */
    @Test
    fun pollWhileActiveExitsImmediatelyWhenOwnershipEnds() =
        runTest {
            val owned = mutableStateOf(true)
            val reads = AtomicInteger()
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = {
                        reads.incrementAndGet()
                        emptyList()
                    },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { owned.value },
                )
            val poller = launch { holder.pollWhileActive(POLL_MS) }
            val expirer = launch { holder.expireFinishedCards() }
            runCurrent()
            assertFalse(poller.isCompleted)
            assertFalse(expirer.isCompleted)

            owned.value = false
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertTrue("poller exits immediately when ownership ends", poller.isCompleted)
            assertTrue("expirer exits immediately when ownership ends", expirer.isCompleted)
            assertEquals(0, reads.get())
        }

    /** Active invite-plan invitees are included in Add members large-group warning projections. */
    @Test
    fun addMembersPendingInviteIdsIncludesActivePlanInviteesForLargeGroupProjection() =
        runBlocking {
            val active =
                plan(
                    id = "p-large",
                    status = AppInvitePlanStatusFfi.ACTIVE,
                    members =
                        (1..40).map { idx ->
                            member(idx.toUInt(), "bb%02d".format(idx), AppInvitePlanMemberStatusFfi.Pending)
                        },
                )
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = { listOf(active) },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { true },
                )
            holder.refresh()
            val rosterSize = LARGE_GROUP_INVITE_WARNING_THRESHOLD - 30
            val roster = (1..rosterSize).map { "aa%04d".format(it) }
            val pending = addMembersPendingInviteIds(listOf("cc01"), holder)
            val projection =
                largeGroupInviteProjection(
                    rosterReady = true,
                    authoritativeMemberIds = roster,
                    activeAccountIdHex = roster.first(),
                    pendingInviteMemberIds = pending,
                    stagedRecipientIds = listOf("dd01"),
                )
            val withoutPlans =
                largeGroupInviteProjection(
                    rosterReady = true,
                    authoritativeMemberIds = roster,
                    activeAccountIdHex = roster.first(),
                    pendingInviteMemberIds = addMembersPendingInviteIds(listOf("cc01"), null),
                    stagedRecipientIds = listOf("dd01"),
                )
            assertEquals(rosterSize + 42, projection?.memberCount)
            assertTrue(projection?.shouldWarn == true)
            assertEquals(rosterSize + 2, withoutPlans?.memberCount)
            assertFalse(withoutPlans?.shouldWarn == true)
        }

    /** Builds an active single-member invite plan fixture. */
    private fun activePlan(
        id: String,
        memberHex: String,
    ) = plan(
        id = id,
        status = AppInvitePlanStatusFfi.ACTIVE,
        updatedAtMs = NOW,
        members = listOf(member(0u, memberHex, AppInvitePlanMemberStatusFfi.Pending)),
    )

    /** Builds a durable invite plan fixture. */
    private fun plan(
        id: String,
        status: AppInvitePlanStatusFfi,
        updatedAtMs: Long = NOW,
        members: List<AppInvitePlanMemberFfi>,
    ) = AppInvitePlanFfi(
        planId = id,
        groupIdHex = GROUP,
        source = AppInvitePlanSourceFfi.INVITE,
        status = status,
        heldReason = null,
        createdAtMs = (NOW - 10_000L).toULong(),
        updatedAtMs = updatedAtMs.toULong(),
        nextAttemptAtMs = 0uL,
        retryAttempts = 0u,
        directoryIncompleteAttempts = 0u,
        nextBatchSeq = 1uL,
        inFlight = null,
        pendingBatches = emptyList(),
        terminalFailureKind = null,
        members = members,
    )

    /** Builds one durable invite plan member fixture. */
    private fun member(
        position: UInt,
        hex: String,
        status: AppInvitePlanMemberStatusFfi,
    ) = AppInvitePlanMemberFfi(
        position = position,
        accountIdHex = hex,
        initialAdmin = false,
        treeMode = AppInviteTreeModeFfi.INLINE,
        status = status,
        updatedAtMs = NOW.toULong(),
    )

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val ALICE = "aa01"
        const val BOB = "bb02"
        const val NOW = 1_700_000_100_000L
        const val POLL_MS = 5_000L
    }
}
