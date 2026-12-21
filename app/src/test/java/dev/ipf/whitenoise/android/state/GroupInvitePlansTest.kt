package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanHoldReasonFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanSourceFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.AppInviteTreeModeFfi
import dev.ipf.marmotkit.EventSizeClassFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.InviteDeliveryFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.OversizedArtifactFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Unit tests for durable invite-plan projection, fencing, dismissal, event filtering, and active-only polling. */
class GroupInvitePlansTest {
    /** Active plans order oldest-first, preserve ReInit lineage and FoundingCreate, and flag queued follow-ups. */
    @Test
    fun projectInvitePlansOrdersActiveAndQueuesFollowUp() {
        val activeFirst =
            plan(
                id = "p-active-1",
                groupId = "earlier-reinit-hop",
                source = AppInvitePlanSourceFfi.FOUNDING_CREATE,
                status = AppInvitePlanStatusFfi.ACTIVE,
                heldReason = AppInvitePlanHoldReasonFfi.GROUP_COMMIT_UNDELIVERED,
                createdAtMs = NOW - 20_000L,
                updatedAtMs = NOW - 10_000L,
                members =
                    listOf(
                        member(0u, ALICE, AppInvitePlanMemberStatusFfi.Confirmed("c1")),
                        member(1u, BOB, AppInvitePlanMemberStatusFfi.InFlight),
                        member(2u, CAROL, AppInvitePlanMemberStatusFfi.Pending),
                    ),
            )
        val activeQueued =
            plan(
                id = "p-active-2",
                status = AppInvitePlanStatusFfi.ACTIVE,
                createdAtMs = NOW - 5_000L,
                updatedAtMs = NOW - 5_000L,
                members = listOf(member(0u, DAVE.uppercase(), AppInvitePlanMemberStatusFfi.Pending)),
            )

        val projected =
            projectInvitePlans(listOf(activeQueued, activeFirst), dismissedThroughMs = 0L, nowMs = NOW) { "Name-$it" }

        assertEquals(listOf("p-active-1", "p-active-2"), projected.cards.map { it.planId })
        assertEquals(
            listOf(GroupInvitePlanPhase.PAUSED_UNDELIVERED, GroupInvitePlanPhase.QUEUED),
            projected.cards.map { it.phase },
        )
        assertEquals(1, projected.cards[0].addedCount)
        assertEquals(2, projected.cards[0].remainingCount)
        assertEquals(3, projected.cards[0].totalCount)
        assertEquals(setOf(BOB, CAROL, DAVE), projected.activeInviteeIds)
        assertTrue(projected.hasActivePlan)
    }

    /** Recent finished failure plans appear with inbox-copy flags while expired terminal plans stay hidden. */
    @Test
    fun projectInvitePlansShowsRecentFinishedFailuresAndDropsExpired() {
        val finishedRecent =
            plan(
                id = "p-finished-recent",
                status = AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES,
                createdAtMs = NOW - 30_000L,
                updatedAtMs = NOW - 1_000L,
                members =
                    listOf(
                        member(0u, ALICE, AppInvitePlanMemberStatusFfi.AlreadyMember),
                        member(
                            1u,
                            EVE,
                            AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.MissingInboxRoute),
                        ),
                    ),
            )
        val finishedTooOld =
            plan(
                id = "p-finished-old",
                status = AppInvitePlanStatusFfi.FAILED,
                createdAtMs = NOW - FINISHED_PLAN_VISIBLE_MS - 10_000L,
                updatedAtMs = NOW - FINISHED_PLAN_VISIBLE_MS - 1L,
                members =
                    listOf(
                        member(
                            0u,
                            EVE,
                            AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NoUsableRelay),
                        ),
                    ),
            )

        val projected =
            projectInvitePlans(listOf(finishedTooOld, finishedRecent), dismissedThroughMs = 0L, nowMs = NOW) {
                "Name-$it"
            }

        assertEquals(listOf("p-finished-recent"), projected.cards.map { it.planId })
        assertEquals(GroupInvitePlanPhase.PARTIAL_FAILURE, projected.cards.single().phase)
        assertFalse(projected.hasActivePlan)
        val failureLine =
            projected.cards
                .single()
                .failures
                .single()
        assertTrue(failureLine.copiesInboxInstructions)
    }

    /** Failure lines cap at MAX_VISIBLE_PLAN_FAILURES, count hidden failures, and collapse group-wide failures. */
    @Test
    fun projectInvitePlansCapsVisibleFailuresAndCollapsesGroupWideFailures() {
        val sevenFailed =
            (0 until 7).map { idx ->
                member(
                    idx.toUInt(),
                    "aa0$idx",
                    AppInvitePlanMemberStatusFfi.Failed(
                        AppInvitePlanMemberFailureFfi.EventTooLarge(
                            OversizedArtifactFfi.WELCOME,
                            EventSizeClassFfi.UNDER64_KIB,
                        ),
                    ),
                )
            }
        val groupWideFailed =
            listOf(
                member(0u, ALICE, AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NotGroupAdmin)),
                member(1u, BOB, AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NotGroupAdmin)),
            )
        val projected =
            projectInvitePlans(
                plans =
                    listOf(
                        plan(
                            id = "p-many",
                            status = AppInvitePlanStatusFfi.FAILED,
                            updatedAtMs = NOW - 1_000L,
                            members = sevenFailed,
                        ),
                        plan(
                            id = "p-group-wide",
                            status = AppInvitePlanStatusFfi.FAILED,
                            updatedAtMs = NOW - 2_000L,
                            members = groupWideFailed,
                        ),
                    ),
                dismissedThroughMs = 0L,
                nowMs = NOW,
            ) { "Person $it" }

        val manyCard = projected.cards[0]
        assertEquals(MAX_VISIBLE_PLAN_FAILURES, manyCard.failures.size)
        assertEquals(2, manyCard.hiddenFailureCount)
        assertNull(manyCard.groupWideFailureRes)

        val groupCard = projected.cards[1]
        assertEquals(R.string.group_invite_plan_group_not_admin, groupCard.groupWideFailureRes)
        assertTrue(groupCard.failures.isEmpty())
        assertEquals(0, groupCard.hiddenFailureCount)
    }

    /** Failed invitees with blank labels stay in visible failures so UI renders a fallback instead of hiding them. */
    @Test
    fun projectInvitePlansKeepsBlankLabelFailedInviteeWithoutHidingIt() {
        val projected =
            projectInvitePlans(
                plans =
                    listOf(
                        plan(
                            id = "p-blank",
                            status = AppInvitePlanStatusFfi.FAILED,
                            updatedAtMs = NOW - 1_000L,
                            members =
                                listOf(
                                    member(
                                        0u,
                                        ALICE,
                                        AppInvitePlanMemberStatusFfi.Failed(
                                            AppInvitePlanMemberFailureFfi.MissingInboxRoute,
                                        ),
                                    ),
                                ),
                        ),
                    ),
                dismissedThroughMs = 0L,
                nowMs = NOW,
            ) { "   " }

        val card = projected.cards.single()
        assertEquals(1, card.failures.size)
        assertEquals("", card.failures.single().label)
        assertTrue(card.failures.single().copiesInboxInstructions)
        assertEquals(0, card.hiddenFailureCount)
    }

    /** Exclusive observer lock prevents two overlapping lifecycles from running concurrent observers on one holder. */
    @Test
    fun runExclusiveObserverPreventsConcurrentObservers() =
        runBlocking {
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = { emptyList() },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { true },
                )
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val concurrent = AtomicInteger()
            var maxConcurrent = 0
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    holder.runExclusiveObserver {
                        maxConcurrent = maxOf(maxConcurrent, concurrent.incrementAndGet())
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        concurrent.decrementAndGet()
                    }
                }
            firstStarted.await()
            val second =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    holder.runExclusiveObserver {
                        maxConcurrent = maxOf(maxConcurrent, concurrent.incrementAndGet())
                        concurrent.decrementAndGet()
                    }
                }
            yield()
            assertFalse(second.isCompleted)
            releaseFirst.complete(Unit)
            first.join()
            second.join()
            assertEquals(1, maxConcurrent)
        }

    /** Dismissing hides finished cards up to their update timestamp, while newer finished plans still appear. */
    @Test
    fun dismissFinishedHidesShownTerminalPlansUntilANewerPlanFinishes() =
        runBlocking {
            val firstFinished =
                plan(
                    id = "p-1",
                    status = AppInvitePlanStatusFfi.FAILED,
                    updatedAtMs = NOW - 5_000L,
                    members =
                        listOf(
                            member(
                                0u,
                                ALICE,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.StageFailed),
                            ),
                        ),
                )
            val newerFinished =
                plan(
                    id = "p-2",
                    status = AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES,
                    updatedAtMs = NOW - 1_000L,
                    members =
                        listOf(
                            member(
                                0u,
                                BOB,
                                AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NoUsableRelay),
                            ),
                        ),
                )
            var stored = listOf(firstFinished)
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = { stored },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { true },
                )

            holder.refresh()
            assertEquals(listOf("p-1"), holder.presentation.cards.map { it.planId })
            holder.dismissFinished()
            assertTrue(holder.presentation.cards.isEmpty())
            assertEquals(NOW - 5_000L, holder.dismissedThroughMs)

            holder.refresh()
            assertTrue(holder.presentation.cards.isEmpty())

            stored = listOf(firstFinished, newerFinished)
            holder.refresh()
            assertEquals(listOf("p-2"), holder.presentation.cards.map { it.planId })
        }

    /** Refresh drops results after ownership ends, retains state on read failure, and serializes concurrent reads. */
    @Test
    fun refreshRespectsOwnershipFencingFailureRetentionAndSerialization() =
        runBlocking {
            val owned = AtomicBoolean(true)
            val fenced =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = {
                        owned.set(false)
                        listOf(activePlan("p-stale", BOB))
                    },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { owned.get() },
                )
            fenced.refresh()
            assertTrue(fenced.presentation.cards.isEmpty())

            val firstRead = CompletableDeferred<List<AppInvitePlanFfi>>()
            val reads = AtomicInteger()
            val active = AtomicInteger()
            var overlapped = false
            var failNext = false
            val holder =
                GroupInvitePlans(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    readPlans = {
                        overlapped = overlapped || active.incrementAndGet() > 1
                        try {
                            check(!failNext) { "native read failed" }
                            if (reads.incrementAndGet() == 1) {
                                firstRead.await()
                            } else {
                                listOf(activePlan("p-newer", CAROL))
                            }
                        } finally {
                            active.decrementAndGet()
                        }
                    },
                    present = { plans, dismissed -> projectInvitePlans(plans, dismissed, NOW) { it } },
                    owns = { true },
                )
            val older = launch(start = CoroutineStart.UNDISPATCHED) { holder.refresh() }
            val newer = launch(start = CoroutineStart.UNDISPATCHED) { holder.refresh() }
            yield()
            firstRead.complete(listOf(activePlan("p-older", ALICE)))
            older.join()
            newer.join()
            assertFalse(overlapped)
            assertEquals(listOf("p-newer"), holder.presentation.cards.map { it.planId })

            failNext = true
            holder.refresh()
            assertEquals(listOf("p-newer"), holder.presentation.cards.map { it.planId })
        }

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

    /** Only GroupStateUpdated and InviteDeliveryChanged for the matching account and group trigger a refresh. */
    @Test
    fun changesInvitePlansFiltersEventsStrictlyByAccountGroupAndType() {
        val stateMatch = MarmotEventFfi.GroupStateUpdated("acc-hex", ACCOUNT, GROUP.uppercase())
        val stateWrongGroup = MarmotEventFfi.GroupStateUpdated("acc-hex", ACCOUNT, "other-group")
        val stateWrongAccount = MarmotEventFfi.GroupStateUpdated("acc-hex", "other-account", GROUP)
        val deliveryMatch =
            MarmotEventFfi.InviteDeliveryChanged(
                "acc-hex",
                ACCOUNT,
                InviteDeliveryFfi(GROUP.uppercase(), ALICE, null, InviteDeliveryStateFfi.Waiting, 1u, 0u, emptyList()),
            )
        val deliveryWrongGroup =
            MarmotEventFfi.InviteDeliveryChanged(
                "acc-hex",
                ACCOUNT,
                InviteDeliveryFfi("other-group", ALICE, null, InviteDeliveryStateFfi.Waiting, 1u, 0u, emptyList()),
            )
        val groupEvent =
            MarmotEventFfi.GroupEvent("acc-hex", ACCOUNT, GROUP, GroupEventKindFfi.GroupCreated)

        assertTrue(stateMatch.changesInvitePlans(ACCOUNT, GROUP))
        assertTrue(deliveryMatch.changesInvitePlans(ACCOUNT, GROUP))
        assertFalse(stateWrongGroup.changesInvitePlans(ACCOUNT, GROUP))
        assertFalse(stateWrongAccount.changesInvitePlans(ACCOUNT, GROUP))
        assertFalse(deliveryWrongGroup.changesInvitePlans(ACCOUNT, GROUP))
        assertFalse(groupEvent.changesInvitePlans(ACCOUNT, GROUP))
    }

    private fun activePlan(
        id: String,
        memberHex: String,
    ) = plan(
        id = id,
        status = AppInvitePlanStatusFfi.ACTIVE,
        updatedAtMs = NOW,
        members = listOf(member(0u, memberHex, AppInvitePlanMemberStatusFfi.Pending)),
    )

    private fun plan(
        id: String,
        groupId: String = GROUP,
        source: AppInvitePlanSourceFfi = AppInvitePlanSourceFfi.INVITE,
        status: AppInvitePlanStatusFfi,
        heldReason: AppInvitePlanHoldReasonFfi? = null,
        createdAtMs: Long = NOW - 10_000L,
        updatedAtMs: Long = NOW,
        members: List<AppInvitePlanMemberFfi>,
    ) = AppInvitePlanFfi(
        planId = id,
        groupIdHex = groupId,
        source = source,
        status = status,
        heldReason = heldReason,
        createdAtMs = createdAtMs.toULong(),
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
        const val CAROL = "cc03"
        const val DAVE = "dd04"
        const val EVE = "ee05"
        const val NOW = 1_700_000_100_000L
        const val POLL_MS = 5_000L
    }
}
