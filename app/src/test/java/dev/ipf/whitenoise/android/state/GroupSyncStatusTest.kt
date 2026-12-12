package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountRecoveryStatusFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.HistoryNoticeCauseFfi
import dev.ipf.marmotkit.HistoryNoticeFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.state.GroupSyncIndicator.Delayed
import dev.ipf.whitenoise.android.state.GroupSyncIndicator.Stalled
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

@OptIn(ExperimentalCoroutinesApi::class)
class GroupSyncStatusTest {
    private var time = START
    private val status = GroupSyncStatus(clock = { time })

    @Test
    fun refusalShowsDelayedUntilItsWindowEnds() {
        status.onRuntimeEvent(refused(GROUP.uppercase()))
        assertEquals(Delayed, activity())
        time += GROUP_SYNC_REFUSAL_TTL_MS - 1
        assertEquals(Delayed, activity())
        time += 1
        assertNull(activity())
    }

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

    @Test
    fun stallOutranksRefusalAndClearsOnEpochChange() {
        status.onRuntimeEvent(refused())
        status.onRuntimeEvent(stall(group = GROUP.uppercase()))
        assertEquals(Stalled, activity())
        status.onRuntimeEvent(epochChanged())
        assertNull(activity())
        assertEquals(GroupSyncFacts(), status.factsFor(ALICE))
    }

    @Test
    fun stallExpiresAfterADay() {
        status.onRuntimeEvent(stall())
        time += GROUP_SYNC_STALL_TTL_MS
        assertNull(activity())
    }

    @Test
    fun eventsStayWithTheirAccount() {
        status.onRuntimeEvent(refused())
        assertNull(status.factsFor(BOB).activity(GROUP, time))
    }

    @Test
    fun routineCatchUpOnlyRefreshesNotices() =
        runTest {
            val sync = GroupSyncStatus(clock = { testScheduler.currentTime })
            var reads = 0
            backgroundScope.launch {
                sync.runReads(ALICE) {
                    val notices = if (++reads == 1) emptyList() else listOf(notice(GROUP))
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

    @Test
    fun backgroundEventsSurviveVisibleReads() =
        runTest {
            status.onRuntimeEvent(stall())
            val first = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(Stalled, activity())

            first.cancel()
            status.onRuntimeEvent(refused(OTHER_GROUP))
            val second = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(Stalled, activity())
            assertEquals(Delayed, status.factsFor(ALICE).activity(OTHER_GROUP, status.now))

            second.cancel()
            backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(Stalled, activity())
            assertEquals(Delayed, status.factsFor(ALICE).activity(OTHER_GROUP, status.now))
        }

    @Test
    fun accountTeardownPreservesWarningsUntilRemoval() =
        runTest {
            status.onRuntimeEvent(stall(ALICE))
            status.onRuntimeEvent(stall(BOB))
            val oldRead = CompletableDeferred<AccountRecoveryStatusFfi>()
            val first = backgroundScope.launch { status.runReads(ALICE) { oldRead.await() } }
            runCurrent()

            status.invalidateRead(ALICE)
            oldRead.complete(recovery(notices = listOf(notice(GROUP))))
            runCurrent()
            first.cancel()

            assertEquals(Stalled, activity())
            assertFalse(status.factsFor(ALICE).hasNotice(GROUP))
            assertEquals(Stalled, status.factsFor(BOB).activity(GROUP, status.now))

            val survivingRead = CompletableDeferred<AccountRecoveryStatusFfi>()
            backgroundScope.launch { status.runReads(BOB) { survivingRead.await() } }
            runCurrent()
            status.forgetAccount(ALICE)
            survivingRead.complete(recovery(notices = listOf(notice(GROUP))))
            runCurrent()

            assertNull(activity())
            assertTrue(status.factsFor(BOB).hasNotice(GROUP))
            assertEquals(Stalled, status.factsFor(BOB).activity(GROUP, status.now))
        }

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
            events.send(stall(BOB))
            runCurrent()
            assertEquals(Stalled, status.factsFor(BOB).activity(GROUP, status.now))

            events.send(epochChanged(BOB))
            runCurrent()
            status.forgetAccount(ALICE)
            assertNull(status.factsFor(BOB).activity(GROUP, status.now))

            status.events.close()
            assertTrue(destroyed)
            assertNull(status.factsFor(BOB))
        }

    @Test
    fun clockAdvancesAtTheNextDeadline() =
        runTest {
            val timed = GroupSyncStatus(clock = { testScheduler.currentTime })
            timed.onRuntimeEvent(refused())
            backgroundScope.launch { timed.runClock() }
            runCurrent()
            assertEquals(Delayed, timed.factsFor(ALICE).activity(GROUP, timed.now))
            advanceTimeBy(GROUP_SYNC_REFUSAL_TTL_MS + 1)
            assertNull(timed.factsFor(ALICE).activity(GROUP, timed.now))
        }

    private fun activity() = status.factsFor(ALICE).activity(GROUP, time)

    private fun stall(
        account: String = ALICE,
        group: String = GROUP,
    ) = MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, account, group, 7uL, 3u)

    private fun epochChanged(account: String = ALICE) =
        MarmotEventFfi.GroupEvent(
            ACCOUNT_ID,
            account,
            GROUP,
            GroupEventKindFfi.EpochChanged(7uL, 8uL),
        )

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
