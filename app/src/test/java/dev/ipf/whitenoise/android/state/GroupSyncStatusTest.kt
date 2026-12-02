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

        assertEquals(GroupSyncIndicator.Delayed, indicator())
        time += GROUP_SYNC_REFUSAL_TTL_MS - 1
        assertEquals(GroupSyncIndicator.Delayed, indicator())
        time += 1
        assertNull(indicator())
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
        assertEquals(GroupSyncIndicator.Stalled, indicator())

        val epochChanged = GroupEventKindFfi.EpochChanged(7uL, 8uL)
        status.onRuntimeEvent(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ALICE, GROUP, epochChanged))
        assertNull(indicator())
        assertEquals(GroupSyncFacts(), status.factsFor(ALICE))
    }

    /** A stall escalation is shown for at most a day. */
    @Test
    fun stallExpiresAfterADay() {
        status.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, ALICE, GROUP, 7uL, 3u))
        time += GROUP_SYNC_STALL_TTL_MS
        assertNull(indicator())
    }

    /** Events for one account never mark another account's group. */
    @Test
    fun eventsStayWithTheirAccount() {
        status.onRuntimeEvent(refused())
        assertNull(status.factsFor(BOB).indicator(GROUP, unrecoverable = false, now = time))
    }

    /** Catching up shows only after the debounce, keeps its start across reads, and hides once the read is stale. */
    @Test
    fun catchingUpWaitsForDebounceAndKeepsItsStart() =
        runTest {
            var reads = 0
            backgroundScope.launch {
                status.runReads(ALICE) {
                    reads++
                    recovery(catchingUp = listOf(GROUP.uppercase()))
                }
            }
            runCurrent()
            assertNull(indicator())

            time += GROUP_SYNC_CATCHING_UP_DEBOUNCE_MS
            assertEquals(GroupSyncIndicator.CatchingUp, indicator())

            time += 10_000
            status.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged(ACCOUNT_ID, ALICE))
            runCurrent()
            assertEquals(2, reads)
            assertEquals(START, status.factsFor(ALICE)?.catchingUpSince?.get(GROUP))

            time += GROUP_SYNC_READ_TRUST_MS
            assertNull(indicator())
        }

    /** A start from a read that is no longer trusted is not reused, so a new catch-up waits for the debounce again. */
    @Test
    fun staleCatchingUpStartIsNotReused() =
        runTest {
            backgroundScope.launch { status.runReads(ALICE) { recovery(catchingUp = listOf(GROUP)) } }
            runCurrent()
            time += GROUP_SYNC_READ_TRUST_MS
            status.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged(ACCOUNT_ID, ALICE))
            runCurrent()
            assertEquals(time, status.factsFor(ALICE)?.catchingUpSince?.get(GROUP))
            assertNull(indicator())
        }

    /** While a group is catching up the status is read again inside the trust window. */
    @Test
    fun catchingUpIsReadAgainBeforeTrustExpires() =
        runTest {
            var reads = 0
            backgroundScope.launch {
                status.runReads(ALICE) {
                    reads++
                    recovery(catchingUp = listOf(GROUP))
                }
            }
            runCurrent()
            advanceTimeBy(GROUP_SYNC_REREAD_MS + 1)
            assertEquals(2, reads)
        }

    /** A history notice outranks live activity, and a failed read hides catching up but keeps the notice. */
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
            time += GROUP_SYNC_CATCHING_UP_DEBOUNCE_MS
            assertEquals(GroupSyncIndicator.MayBeMissing, indicator())
            assertEquals(GroupSyncIndicator.CatchingUp, status.factsFor(ALICE).activity(GROUP, time))

            fail = true
            status.onRuntimeEvent(MarmotEventFfi.HistoryNoticesChanged(ACCOUNT_ID, ALICE))
            runCurrent()
            assertTrue(status.factsFor(ALICE).hasNotice(GROUP))
            assertNull(status.factsFor(ALICE).activity(GROUP, time))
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

            aliceRead.complete(recovery(catchingUp = listOf(GROUP)))
            runCurrent()
            alice.cancel()
            assertNull(status.factsFor(ALICE)?.readAt)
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
            assertEquals(GroupSyncIndicator.Stalled, indicator())

            first.cancel()
            status.onRuntimeEvent(refused(OTHER_GROUP))
            val second = backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, indicator())
            assertEquals(GroupSyncIndicator.Delayed, status.rowIndicator(ALICE, OTHER_GROUP, unrecoverable = false))

            second.cancel()
            backgroundScope.launch { status.runReads(ALICE) { recovery() } }
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, indicator())
            assertEquals(GroupSyncIndicator.Delayed, status.rowIndicator(ALICE, OTHER_GROUP, unrecoverable = false))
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

            assertEquals(GroupSyncIndicator.Stalled, indicator())
            assertNull(status.factsFor(ALICE)?.readAt)
            assertEquals(GroupSyncIndicator.Stalled, status.rowIndicator(BOB, GROUP, unrecoverable = false))

            val survivingRead = CompletableDeferred<AccountRecoveryStatusFfi>()
            backgroundScope.launch { status.runReads(BOB) { survivingRead.await() } }
            runCurrent()
            status.forgetAccount(ALICE)
            survivingRead.complete(recovery())
            runCurrent()

            assertNull(indicator())
            assertEquals(time, status.factsFor(BOB)?.readAt)
            assertEquals(GroupSyncIndicator.Stalled, status.rowIndicator(BOB, GROUP, unrecoverable = false))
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
            events.send(MarmotEventFfi.EpochStallEscalated(ACCOUNT_ID, BOB, GROUP, 7uL, 3u))
            runCurrent()
            assertEquals(GroupSyncIndicator.Stalled, status.rowIndicator(BOB, GROUP, unrecoverable = false))

            val epochChanged = GroupEventKindFfi.EpochChanged(7uL, 8uL)
            events.send(MarmotEventFfi.GroupEvent(ACCOUNT_ID, BOB, GROUP, epochChanged))
            runCurrent()
            status.forgetAccount(ALICE)
            assertNull(status.rowIndicator(BOB, GROUP, unrecoverable = false))

            status.events.close()
            assertTrue(destroyed)
            assertNull(status.factsFor(BOB))
        }

    /** The presentation clock moves at the debounce deadline, so catching up appears without another event. */
    @Test
    fun clockAdvancesAtTheNextDeadline() =
        runTest {
            val timed = GroupSyncStatus(clock = { testScheduler.currentTime })
            backgroundScope.launch { timed.runReads(ALICE) { recovery(catchingUp = listOf(GROUP)) } }
            backgroundScope.launch { timed.runClock() }
            runCurrent()
            assertNull(timed.rowIndicator(ALICE, GROUP, unrecoverable = false))

            advanceTimeBy(GROUP_SYNC_CATCHING_UP_DEBOUNCE_MS + 1)
            assertEquals(GroupSyncIndicator.CatchingUp, timed.rowIndicator(ALICE, GROUP, unrecoverable = false))
        }

    /** An unrecoverable group reads as missing messages on its row. */
    @Test
    fun unrecoverableGroupShowsMayBeMissing() {
        assertEquals(GroupSyncIndicator.MayBeMissing, status.rowIndicator(ALICE, GROUP, unrecoverable = true))
    }

    private fun indicator() = status.factsFor(ALICE).indicator(GROUP, unrecoverable = false, now = time)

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
