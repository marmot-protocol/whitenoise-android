package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountRecoveryStatusFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.HistoryNoticeCauseFfi
import dev.ipf.marmotkit.HistoryNoticeFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Per-group sync facts: event intake, recovery status reads, expiry, and account and runtime changes. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupSyncStatusTest {
    private var time = START
    private val status = GroupSyncStatus(clock = { time })

    /** Delivery refusals alone stay quiet and cannot renew a confirmed stall. */
    @Test
    fun deliveryRefusalsNeitherStartNorExtendStall() {
        val reasons =
            listOf(
                "transport_deferred_capacity",
                "transport_deferred_retry_budget",
                "transport_deferred_residence_budget",
                "unknown_resource",
            )
        for (reason in reasons) {
            status.onRuntimeEvent(refused(resource = reason))
            assertNull(reason, status.factsFor(ALICE))
        }

        status.onRuntimeEvent(stalled())
        time += GROUP_SYNC_STALL_TTL_MS - 1
        for (reason in reasons) {
            status.onRuntimeEvent(refused(resource = reason))
            assertEquals(
                reason,
                START,
                status
                    .factsFor(ALICE)
                    ?.stalls
                    ?.get(GROUP)
                    ?.reportedAt,
            )
            assertEquals(reason, GroupSyncIndicator.Stalled, activity())
        }
        time += 1
        assertNull(activity())
    }

    /** A native stall clears only when the group moves beyond the stalled epoch. */
    @Test
    fun stallClearsOnlyWhenTheGroupMovesBeyondItsStalledEpoch() {
        status.onRuntimeEvent(MarmotEventFfi.GroupStateUpdated(ACCOUNT_ID, ALICE, GROUP))
        assertNull(activity())

        status.onRuntimeEvent(stalled(group = GROUP.uppercase()))
        assertEquals(GroupSyncIndicator.Stalled, activity())

        status.onRuntimeEvent(stalled(epoch = 5uL))
        val olderEpoch = GroupEventKindFfi.EpochChanged(5uL, 6uL)
        val equalEpoch = GroupEventKindFfi.EpochChanged(6uL, 7uL)
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, GROUP, olderEpoch))
        assertEquals(GroupSyncIndicator.Stalled, activity())
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, GROUP, equalEpoch))
        assertEquals(GroupSyncIndicator.Stalled, activity())

        val epochChanged = GroupEventKindFfi.EpochChanged(7uL, 8uL)
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, GROUP, epochChanged))
        assertNull(activity())
        assertEquals(GroupSyncFacts(), status.factsFor(ALICE))
    }

    /** A delayed convergence read can clear its original stall only, even after sign-out and label reuse. */
    @Test
    fun readProgressClearsOnlyTheCapturedAccountAndChatStall() {
        status.onRuntimeEvent(stalled())
        val observed = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        status.onRuntimeEvent(stalled(group = OTHER_GROUP))
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))
        status.confirmGroupProgress(observed, null)
        status.confirmGroupProgress(observed, 7uL)
        assertEquals(GroupSyncIndicator.Stalled, activity())
        assertEquals(2, status.factsFor(ALICE)?.stalls?.size)
        assertEquals(1, status.factsFor(BOB)?.stalls?.size)

        status.onRuntimeEvent(stalled())
        status.confirmGroupProgress(observed, 8uL)
        assertEquals(GroupSyncIndicator.Stalled, activity())
        val beforeSignOut = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        status.forgetAccount(ALICE)
        status.onRuntimeEvent(stalled())
        status.confirmGroupProgress(beforeSignOut, 8uL)
        assertEquals(GroupSyncIndicator.Stalled, activity())
        status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0), 8uL)
        assertNull(activity())
    }

    /** A local read can return before the process event stream delivers an already-queued escalation. */
    @Test
    fun lateEscalationRespectsTheHighestConfirmedEpochForItsChat() {
        val queuedStall = stalled()
        val firstRead = status.captureGroupProgressRead(ALICE, GROUP.uppercase(), runtimeGeneration = 0)
        status.confirmGroupProgress(firstRead, 8uL)
        val laterRead = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        status.confirmGroupProgress(laterRead, 6uL)
        status.confirmGroupProgress(laterRead, null)

        status.onRuntimeEvent(queuedStall)
        assertNull(activity())
        status.onRuntimeEvent(stalled(group = OTHER_GROUP))
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))
        assertEquals(GroupSyncIndicator.Stalled, status.factsFor(ALICE).activity(OTHER_GROUP, time))
        assertEquals(GroupSyncIndicator.Stalled, status.factsFor(BOB).activity(GROUP, time))

        status.onRuntimeEvent(stalled(epoch = 8uL))
        assertEquals(GroupSyncIndicator.Stalled, activity())
        status.onRuntimeEvent(stalled(epoch = 9uL))
        assertEquals(
            9uL,
            status
                .factsFor(ALICE)
                ?.stalls
                ?.get(GROUP)
                ?.epoch,
        )
    }

    /** Account removal and runtime replacement retire the evidence that can hide an older escalation. */
    @Test
    fun confirmedProgressStaysWithItsAccountAndRuntime() =
        runTest {
            var runtime = 7
            val sync = GroupSyncStatus(clock = { time }, currentRuntimeGeneration = { runtime })
            val aliceRead = sync.captureGroupProgressRead(ALICE, GROUP, runtime)
            val bobRead = sync.captureGroupProgressRead(BOB, GROUP, runtime)
            sync.confirmGroupProgress(aliceRead, 8uL)
            sync.confirmGroupProgress(bobRead, 8uL)
            sync.forgetAccount(ALICE)
            sync.confirmGroupProgress(aliceRead, 9uL)
            sync.onRuntimeEvent(stalled())
            val bobStall = MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u)
            sync.onRuntimeEvent(bobStall)
            assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(ALICE).activity(GROUP, time))
            assertNull(sync.factsFor(BOB).activity(GROUP, time))

            val oldRuntimeRead = sync.captureGroupProgressRead(BOB, GROUP, runtime)
            runtime = 8
            sync.confirmGroupProgress(oldRuntimeRead, 9uL)
            sync.onRuntimeEvent(bobStall)
            assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(BOB).activity(GROUP, time))

            sync.confirmGroupProgress(sync.captureGroupProgressRead(BOB, GROUP, runtime), 8uL)
            assertNull(sync.factsFor(BOB).activity(GROUP, time))
            val preCloseRead = sync.captureGroupProgressRead(BOB, GROUP, runtime)
            sync.events.close()
            sync.confirmGroupProgress(preCloseRead, 9uL)
            sync.onRuntimeEvent(bobStall)
            assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(BOB).activity(GROUP, time))
        }

    /** A background removal may forget another account while the visible chat's read is in flight. */
    @Test
    fun removingAnotherAccountPreservesInFlightProgress() {
        val aliceRead = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        val bobRead = status.captureGroupProgressRead(BOB, GROUP, runtimeGeneration = 0)
        status.forgetAccount(BOB)

        status.confirmGroupProgress(aliceRead, 8uL)
        status.confirmGroupProgress(bobRead, 8uL)
        status.onRuntimeEvent(stalled())
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))

        assertNull(activity())
        assertEquals(GroupSyncIndicator.Stalled, status.factsFor(BOB).activity(GROUP, time))
    }

    /** A locally removed chat can receive a new Welcome under the same id and runtime. */
    @Test
    fun forgettingLocalGroupRetiresItsOwnEvidenceAndInFlightRead() {
        val removedRead = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        val otherChatRead = status.captureGroupProgressRead(ALICE, OTHER_GROUP, runtimeGeneration = 0)
        val otherAccountRead = status.captureGroupProgressRead(BOB, GROUP, runtimeGeneration = 0)
        status.confirmGroupProgress(removedRead, 8uL)

        status.forgetGroupProgress(ALICE, GROUP.uppercase())
        status.confirmGroupProgress(removedRead, 9uL)
        status.confirmGroupProgress(otherChatRead, 9uL)
        status.confirmGroupProgress(otherAccountRead, 9uL)
        status.onRuntimeEvent(stalled())
        status.onRuntimeEvent(stalled(group = OTHER_GROUP))
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))

        assertEquals(GroupSyncIndicator.Stalled, activity())
        assertNull(status.factsFor(ALICE).activity(OTHER_GROUP, time))
        assertNull(status.factsFor(BOB).activity(GROUP, time))

        status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0), 8uL)
        assertNull(activity())
    }

    /** A rejoin can install a local copy whose epoch is behind the one the previous copy confirmed. */
    @Test
    fun rejoinRetiresThePreviousCopysProgressAndInFlightRead() {
        status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0), 4uL)
        val previousCopyRead = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        val otherChatRead = status.captureGroupProgressRead(ALICE, OTHER_GROUP, runtimeGeneration = 0)
        val otherAccountRead = status.captureGroupProgressRead(BOB, GROUP, runtimeGeneration = 0)

        status.onRuntimeEvent(MarmotEventFfi.GroupJoined(ACCOUNT_ID, ALICE, GROUP.uppercase()))
        status.confirmGroupProgress(previousCopyRead, 4uL)
        status.confirmGroupProgress(otherChatRead, 4uL)
        status.confirmGroupProgress(otherAccountRead, 4uL)
        status.onRuntimeEvent(stalled(epoch = 3uL))
        status.onRuntimeEvent(stalled(group = OTHER_GROUP, epoch = 3uL))
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 3uL, 3u))

        assertEquals(GroupSyncIndicator.Stalled, activity())
        assertNull(status.factsFor(ALICE).activity(OTHER_GROUP, time))
        assertNull(status.factsFor(BOB).activity(GROUP, time))
    }

    /** The previous copy's stall neither outlives a rejoin nor raises the epoch that clears the new copy's stall. */
    @Test
    fun rejoinDropsThePreviousCopysStall() {
        status.onRuntimeEvent(stalled(epoch = 7uL))
        status.onRuntimeEvent(stalled(group = OTHER_GROUP))
        status.onRuntimeEvent(MarmotEventFfi.GroupJoined(ACCOUNT_ID, ALICE, GROUP))
        assertNull(activity())
        assertEquals(GroupSyncIndicator.Stalled, status.factsFor(ALICE).activity(OTHER_GROUP, time))

        status.onRuntimeEvent(stalled(epoch = 3uL))
        assertEquals(GroupSyncIndicator.Stalled, activity())
        status.onRuntimeEvent(epochChanged(from = 3uL, to = 4uL))
        assertNull(activity())
    }

    /** After a rollback, the higher epoch confirmed before it cannot hide a stall at the restored epoch. */
    @Test
    fun rollbackRetiresConfirmedProgressAndInFlightRead() {
        status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0), 9uL)
        val readBeforeRollback = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)

        status.onRuntimeEvent(epochChanged(from = 9uL, to = 8uL))
        status.confirmGroupProgress(readBeforeRollback, 9uL)
        status.onRuntimeEvent(stalled(epoch = 8uL))

        assertEquals(GroupSyncIndicator.Stalled, activity())
    }

    /** A queued forward change that a read has already passed is not a rollback. */
    @Test
    fun lateForwardChangeKeepsNewerConfirmedProgress() {
        status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0), 9uL)

        status.onRuntimeEvent(epochChanged(from = 7uL, to = 8uL))
        status.onRuntimeEvent(stalled(epoch = 8uL))

        assertNull(activity())
    }

    /** A newly captured warning needs a current read before the warning can be dismissed. */
    @Test
    fun escalationDuringReadRequestsFreshConfirmationOnlyAfterAdvancement() {
        val beforeStall = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        status.onRuntimeEvent(stalled())

        assertFalse(status.confirmGroupProgress(beforeStall, 7uL))
        assertTrue(status.confirmGroupProgress(beforeStall, 8uL))
        assertEquals(GroupSyncIndicator.Stalled, activity())

        val current = status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0)
        assertFalse(status.confirmGroupProgress(current, 8uL))
        assertNull(activity())
    }

    /** The oldest sampled chats can age out even when no stall event ever arrives for them. */
    @Test
    fun rememberedProgressIsBoundedAcrossChats() {
        status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, GROUP, runtimeGeneration = 0), 8uL)
        val laterChats = (1..MAX_GROUP_SYNC_PROGRESS_CHATS).map { it.toString(16).padStart(64, '0') }
        laterChats.forEach { group ->
            status.confirmGroupProgress(status.captureGroupProgressRead(ALICE, group, runtimeGeneration = 0), 8uL)
        }

        status.onRuntimeEvent(stalled(group = laterChats.first()))
        assertNull(status.factsFor(ALICE).activity(laterChats.first(), time))
        status.onRuntimeEvent(stalled())
        assertEquals(GroupSyncIndicator.Stalled, activity())
    }

    /** A stall escalation is shown for at most a day. */
    @Test
    fun stallExpiresAfterADay() {
        status.onRuntimeEvent(stalled())
        time += GROUP_SYNC_STALL_TTL_MS
        assertNull(activity())
    }

    /** A stall and progress events only affect their own account and group. */
    @Test
    fun eventsStayWithTheirAccountAndGroup() {
        status.onRuntimeEvent(stalled())
        assertNull(status.factsFor(BOB).activity(GROUP, time))
        assertNull(status.factsFor(ALICE).activity(OTHER_GROUP, time))

        val epochChanged = GroupEventKindFfi.EpochChanged(7uL, 8uL)
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, BOB, GROUP, epochChanged))
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, OTHER_GROUP, epochChanged))
        assertEquals(GroupSyncIndicator.Stalled, activity())
    }

    /** Routine history fetches leave the chat clear. Notices can still appear on a later refresh. */
    @Test
    fun routineCatchUpOnlyRefreshesNotices() =
        runTest {
            val sync = GroupSyncStatus(clock = { testScheduler.currentTime })
            var reads = 0
            backgroundScope.launch {
                sync.runReads(ALICE) {
                    reads++
                    val notices = if (reads == 1) emptyList() else listOf(notice(GROUP))
                    recovery(catchingUp = listOf(GROUP), notices = notices)
                }
            }
            runCurrent()
            assertEquals(1, reads)
            assertNull(sync.factsFor(ALICE).activity(GROUP, testScheduler.currentTime))
            assertFalse(sync.factsFor(ALICE).hasNotice(GROUP))

            advanceTimeBy(GROUP_SYNC_REREAD_MS + 1)
            assertEquals(2, reads)
            assertNull(sync.factsFor(ALICE).activity(GROUP, testScheduler.currentTime))
            assertTrue(sync.factsFor(ALICE).hasNotice(GROUP))
        }

    /** A failed recovery read keeps the last history notice. */
    @Test
    fun failedReadKeepsNotices() =
        runTest {
            var fail = false
            backgroundScope.launch {
                status.runReads(ALICE) {
                    check(!fail) { "read failed" }
                    recovery(catchingUp = listOf(GROUP), notices = listOf(notice(GROUP.uppercase())))
                }
            }
            runCurrent()
            assertTrue(status.factsFor(ALICE).hasNotice(GROUP))

            fail = true
            status.onRuntimeEvent(MarmotEventFfi.HistoryNoticesChanged(ACCOUNT_ID, ALICE))
            runCurrent()
            assertTrue(status.factsFor(ALICE).hasNotice(GROUP))
        }

    /** A read that finishes after the account switched is dropped instead of landing on the new account. */
    @Test
    fun lateReadAfterAccountSwitchIsDropped() =
        runTest {
            val aliceRead = CompletableDeferred<AccountRecoveryStatusFfi>()
            val alice = backgroundScope.launch { status.runReads(ALICE) { aliceRead.await() } }
            runCurrent()
            backgroundScope.launch { status.runReads(BOB) { recovery() } }
            runCurrent()

            aliceRead.complete(recovery(notices = listOf(notice(GROUP))))
            runCurrent()
            alice.cancel()
            assertFalse(status.factsFor(ALICE).hasNotice(GROUP))
        }

    /** Only a read that began at or after the caller's floor reports message recovery; an older one stays unknown. */
    @Test
    fun recoveryEvidenceIgnoresReadsBeganBeforeTheFloor() =
        runTest {
            val reads = Channel<CompletableDeferred<AccountRecoveryStatusFfi>>(Channel.UNLIMITED)
            backgroundScope.launch {
                status.runReads(ALICE) {
                    val read = CompletableDeferred<AccountRecoveryStatusFfi>()
                    reads.send(read)
                    read.await()
                }
            }
            runCurrent()
            val olderRead = reads.receive()
            val floor = status.requestRecoveryRead()

            olderRead.complete(recovery())
            runCurrent()
            assertEquals(MessageRecoveryEvidence.Unknown, status.factsFor(ALICE).messageRecovery(floor))
            assertEquals(MessageRecoveryEvidence.Unknown, status.factsFor(ALICE).messageRecovery(null))

            reads.receive().complete(recovery(catchingUp = listOf(GROUP)))
            runCurrent()
            assertEquals(MessageRecoveryEvidence.Outstanding, status.factsFor(ALICE).messageRecovery(floor))

            status.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged(ACCOUNT_ID, ALICE))
            runCurrent()
            reads.receive().complete(recovery())
            runCurrent()
            assertEquals(MessageRecoveryEvidence.Settled, status.factsFor(ALICE).messageRecovery(floor))
            assertEquals(
                MessageRecoveryEvidence.Unknown,
                status.factsFor(ALICE).messageRecovery(status.requestRecoveryRead()),
            )
        }

    /** A read that was running when recovery changed is stale, so its idle result cannot settle the floor. */
    @Test
    fun readRunningWhenRecoveryChangesIsNotEvidence() =
        runTest {
            val reads = Channel<CompletableDeferred<AccountRecoveryStatusFfi>>(Channel.UNLIMITED)
            backgroundScope.launch {
                status.runReads(ALICE) {
                    val read = CompletableDeferred<AccountRecoveryStatusFfi>()
                    reads.send(read)
                    read.await()
                }
            }
            runCurrent()
            val floor = status.requestRecoveryRead()
            reads.receive().complete(recovery())
            runCurrent()
            val floorRead = reads.receive()

            status.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged(ACCOUNT_ID, ALICE))
            floorRead.complete(recovery())
            runCurrent()
            assertEquals(MessageRecoveryEvidence.Unknown, status.factsFor(ALICE).messageRecovery(floor))

            reads.receive().complete(recovery(catchingUp = listOf(GROUP)))
            runCurrent()
            assertEquals(MessageRecoveryEvidence.Outstanding, status.factsFor(ALICE).messageRecovery(floor))
        }

    /** The inbox catching up keeps recovery outstanding and rereads on the catching-up cadence. */
    @Test
    fun inboxCatchingUpIsOutstanding() =
        runTest {
            var reads = 0
            var inbox = true
            backgroundScope.launch {
                status.runReads(ALICE) {
                    reads++
                    AccountRecoveryStatusFfi(emptyList(), inbox, emptyList())
                }
            }
            val floor = status.requestRecoveryRead()
            runCurrent()
            assertEquals(MessageRecoveryEvidence.Outstanding, status.factsFor(ALICE).messageRecovery(floor))

            inbox = false
            advanceTimeBy(GROUP_SYNC_REREAD_MS + 1)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(MessageRecoveryEvidence.Settled, status.factsFor(ALICE).messageRecovery(floor))
        }

    /** A change event for an account that is not being read does not trigger a read. */
    @Test
    fun otherAccountChangeDoesNotRead() =
        runTest {
            var reads = 0
            backgroundScope.launch {
                status.runReads(ALICE) {
                    reads++
                    recovery()
                }
            }
            runCurrent()
            status.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged(ACCOUNT_ID, BOB))
            runCurrent()
            assertEquals(1, reads)
        }

    /** Background events survive unbinding and rebinding the visible read. */
    @Test
    fun backgroundEventsSurviveVisibleReads() =
        runTest {
            status.onRuntimeEvent(stalled())
            val first = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, activity())

            first.cancel()
            status.onRuntimeEvent(stalled(group = OTHER_GROUP))
            val second = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, activity())
            assertEquals(GroupSyncIndicator.Stalled, status.factsFor(ALICE).activity(OTHER_GROUP, status.now))

            second.cancel()
            backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, activity())
            assertEquals(GroupSyncIndicator.Stalled, status.factsFor(ALICE).activity(OTHER_GROUP, status.now))
        }

    /** Teardown fences late reads and successful removal drops only the removed account's facts. */
    @Test
    fun accountTeardownPreservesWarningsUntilRemoval() =
        runTest {
            status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, ALICE, GROUP, 7uL, 3u))
            status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))
            val oldRead = CompletableDeferred<AccountRecoveryStatusFfi>()
            val first = backgroundScope.launch { status.runReads(ALICE) { oldRead.await() } }
            runCurrent()

            status.invalidateRead(ALICE)
            oldRead.complete(recovery(notices = listOf(notice(GROUP))))
            runCurrent()
            first.cancel()

            assertEquals(GroupSyncIndicator.Stalled, activity())
            assertFalse(status.factsFor(ALICE).hasNotice(GROUP))
            assertEquals(GroupSyncIndicator.Stalled, status.factsFor(BOB).activity(GROUP, status.now))

            val survivingRead = CompletableDeferred<AccountRecoveryStatusFfi>()
            backgroundScope.launch { status.runReads(BOB) { survivingRead.await() } }
            runCurrent()
            status.forgetAccount(ALICE)
            survivingRead.complete(recovery(notices = listOf(notice(GROUP))))
            runCurrent()

            assertNull(activity())
            assertTrue(status.factsFor(BOB).hasNotice(GROUP))
            assertEquals(GroupSyncIndicator.Stalled, status.factsFor(BOB).activity(GROUP, status.now))
        }

    /** Removing one account leaves sync events flowing for the other. */
    @Test
    fun survivingAccountReceivesSyncEventsThroughTeardown() =
        runTest {
            val events = Channel<MarmotEventFfi>(Channel.UNLIMITED)
            var subscribed = false
            var destroyed = false
            status.events.start(backgroundScope, StandardTestDispatcher(testScheduler)) {
                subscribed = true
                object : RuntimeEventStream {
                    override suspend fun next(): MarmotEventFfi = events.receive()

                    override fun destroy() {
                        destroyed = true
                    }
                }
            }
            assertTrue(subscribed)

            status.invalidateRead(ALICE)
            events.send(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, status.factsFor(BOB).activity(GROUP, status.now))

            val epochChanged = GroupEventKindFfi.EpochChanged(7uL, 8uL)
            events.send(MarmotEventFfi.GroupEvent(ACCOUNT_ID, BOB, GROUP, epochChanged))
            runCurrent()
            status.forgetAccount(ALICE)
            assertNull(status.factsFor(BOB).activity(GROUP, status.now))

            status.events.close()
            assertTrue(destroyed)
            assertNull(status.factsFor(BOB))
        }

    /** The presentation clock clears a stall warning at its deadline without another event. */
    @Test
    fun clockAdvancesAtTheNextDeadline() =
        runTest {
            val timed = GroupSyncStatus(clock = { testScheduler.currentTime })
            timed.onRuntimeEvent(stalled())
            backgroundScope.launch { timed.runClock() }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, timed.factsFor(ALICE).activity(GROUP, timed.now))

            advanceTimeBy(GROUP_SYNC_STALL_TTL_MS + 1)
            assertNull(timed.factsFor(ALICE).activity(GROUP, timed.now))
        }

    /** The warning derived for the test's default group and account. */
    private fun activity() = status.factsFor(ALICE).activity(GROUP, time)

    /** Reports a confirmed stall scoped to the requested group and epoch. */
    private fun stalled(
        group: String = GROUP,
        epoch: ULong = 7uL,
    ) = MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, ALICE, group, epoch, 3u)

    /** Reports that the default account's chat moved between two epochs. */
    private fun epochChanged(
        from: ULong,
        to: ULong,
    ) = MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, GROUP, GroupEventKindFfi.EpochChanged(from, to))

    /** Reports a delivery refusal without evidence that the epoch is stalled. */
    private fun refused(resource: String) =
        MarmotEventFfi.GroupEvent(
            ACCOUNT_ID,
            ALICE,
            GROUP,
            GroupEventKindFfi.TransportObjectResourceRefused("message", resource),
        )

    private fun recovery(
        catchingUp: List<String> = emptyList(),
        notices: List<HistoryNoticeFfi> = emptyList(),
    ) = AccountRecoveryStatusFfi(catchingUp, false, notices)

    private fun notice(group: String) = HistoryNoticeFfi("notice", HistoryNoticeCauseFfi.EPOCH_GAP, group, 1uL)

    private companion object {
        const val START = 1_000_000L
        const val ACCOUNT_ID = "account-id"
        const val ALICE = "alice"
        const val BOB = "bob"
        const val GROUP = "abcdef01"
        const val OTHER_GROUP = "abcdef02"
    }
}
