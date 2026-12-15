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

    /** One refusal marks the group behind for the refusal window, then it clears without another event. */
    @Test
    fun refusalShowsDelayedUntilItsWindowEnds() {
        status.onRuntimeEvent(refused(GROUP.uppercase()))

        assertEquals(GroupSyncIndicator.Delayed, activity())
        time += GROUP_SYNC_REFUSAL_TTL_MS - 1
        assertEquals(GroupSyncIndicator.Delayed, activity())
        time += 1
        assertNull(activity())
    }

    /** A flood of refusals rewrites the group's time at most once per throttle window. */
    @Test
    fun refusalFloodIsThrottled() {
        status.onRuntimeEvent(refused())
        time += GROUP_SYNC_REFUSAL_THROTTLE_MS - 1
        status.onRuntimeEvent(refused())
        assertEquals(START, status.factsFor(ALICE)?.refusedAt?.get(GROUP))

        time += 1
        status.onRuntimeEvent(refused())
        assertEquals(time, status.factsFor(ALICE)?.refusedAt?.get(GROUP))
    }

    /** An escalation outranks a refusal, lasts a day, and both clear when the group's epoch moves. */
    @Test
    fun stallOutranksRefusalAndClearsOnEpochChange() {
        status.onRuntimeEvent(refused())
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, ALICE, GROUP.uppercase(), 7uL, 3u))
        assertEquals(GroupSyncIndicator.Stalled, activity())

        val epochChanged = GroupEventKindFfi.EpochChanged(7uL, 8uL)
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, GROUP, epochChanged))
        assertNull(activity())
        assertEquals(GroupSyncFacts(), status.factsFor(ALICE))
    }

    /** A stall escalation is shown for at most a day. */
    @Test
    fun stallExpiresAfterADay() {
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, ALICE, GROUP, 7uL, 3u))
        time += GROUP_SYNC_STALL_TTL_MS
        assertNull(activity())
    }

    /** Events for one account never mark another account's group. */
    @Test
    fun eventsStayWithTheirAccount() {
        status.onRuntimeEvent(refused())
        assertNull(status.factsFor(BOB).activity(GROUP, time))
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
            status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, ALICE, GROUP, 7uL, 3u))
            val first = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, activity())

            first.cancel()
            status.onRuntimeEvent(refused(OTHER_GROUP))
            val second = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, activity())
            assertEquals(GroupSyncIndicator.Delayed, status.factsFor(ALICE).activity(OTHER_GROUP, status.now))

            second.cancel()
            backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, activity())
            assertEquals(GroupSyncIndicator.Delayed, status.factsFor(ALICE).activity(OTHER_GROUP, status.now))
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

    /** The presentation clock clears a delay warning at its deadline without another event. */
    @Test
    fun clockAdvancesAtTheNextDeadline() =
        runTest {
            val timed = GroupSyncStatus(clock = { testScheduler.currentTime })
            timed.onRuntimeEvent(refused())
            backgroundScope.launch { timed.runClock() }
            runCurrent()
            assertEquals(GroupSyncIndicator.Delayed, timed.factsFor(ALICE).activity(GROUP, timed.now))

            advanceTimeBy(GROUP_SYNC_REFUSAL_TTL_MS + 1)
            assertNull(timed.factsFor(ALICE).activity(GROUP, timed.now))
        }

    /** The warning derived for the test's default group and account. */
    private fun activity() = status.factsFor(ALICE).activity(GROUP, time)

    private fun refused(group: String = GROUP) =
        MarmotEventFfi.GroupEvent(
            ACCOUNT_ID,
            ALICE,
            group,
            GroupEventKindFfi.TransportObjectResourceRefused("message", "deferred_capacity"),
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
