package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupPendingCommitFfi
import dev.ipf.marmotkit.GroupPendingCommitStateFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pins native state, visible-only polling, ownership retirement, and conflated wake scheduling. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupPendingCommitWatchTest {
    /** A known absence clears either visible native state immediately. */
    @Test
    fun nullThenSendingThenStuckThenClearedFollowsEachRead() =
        runTest {
            var answer: GroupPendingCommitFfi? = null
            val watch = GroupPendingCommitWatch({ PendingCommitRead.Known(answer) }, { true })
            assertNull(watch.readOnce())
            assertNull(watch.pending)
            answer = pendingCommitFixture()
            assertEquals(15_000L, watch.readOnce())
            assertEquals(GroupPendingCommitNoticeKind.Sending, groupPendingCommitNotice(watch.pending))
            answer = pendingCommitFixture(GroupPendingCommitStateFfi.STUCK)
            assertEquals(60_000L, watch.readOnce())
            assertEquals(GroupPendingCommitNoticeKind.Stuck, groupPendingCommitNotice(watch.pending))
            answer = null
            assertNull(watch.readOnce())
            assertNull(watch.pending)
        }

    /** Read failures preserve the last visible answer and its normal native-state cadence. */
    @Test
    fun failedReadKeepsTheLastAnswerWithoutInventingAnInvisibleRetry() =
        runTest {
            var answer: PendingCommitRead = PendingCommitRead.Failed
            val watch = GroupPendingCommitWatch({ answer }, { true })
            assertNull(watch.readOnce())
            for (state in GroupPendingCommitStateFfi.entries) {
                val record = pendingCommitFixture(state)
                answer = PendingCommitRead.Known(record)
                val interval = watch.readOnce()
                answer = PendingCommitRead.Failed
                assertEquals(interval, watch.readOnce())
                assertEquals(record, watch.pending)
            }
            answer = PendingCommitRead.Known(pendingCommitFixture(kind = "self_update"))
            assertNull(watch.readOnce())
            answer = PendingCommitRead.Failed
            assertNull(watch.readOnce())
        }

    /** Losing ownership clears an already visible answer, including a completion suspended across the switch. */
    @Test
    fun lostOwnershipClearsExistingStateAndRejectsLateCompletion() =
        runTest {
            var owned = true
            var gate: CompletableDeferred<Unit>? = null
            val watch =
                GroupPendingCommitWatch(
                    read = {
                        gate?.await()
                        PendingCommitRead.Known(pendingCommitFixture())
                    },
                    owns = { owned },
                )
            watch.readOnce()
            gate = CompletableDeferred()
            val read = launch { assertNull(watch.readOnce()) }
            runCurrent()
            owned = false
            gate.complete(Unit)
            read.join()
            assertNull(watch.pending)
            assertNull(watch.readOnce())
        }

    /** Clearing on disposal fences a late answer even before the external ownership predicate changes. */
    @Test
    fun clearInvalidatesAnInflightPublication() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val watch =
                GroupPendingCommitWatch({
                    gate.await()
                    PendingCommitRead.Known(pendingCommitFixture())
                }, { true })
            val read = launch { watch.readOnce() }
            runCurrent()
            watch.clear()
            gate.complete(Unit)
            read.join()
            assertNull(watch.pending)
        }

    /** Requests queued before entry are covered by the first read; in-flight requests cause only one follow-up. */
    @Test
    fun staleStartupWakesAreDrainedAndInflightRequestsAreConflated() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var reads = 0
            val watch =
                GroupPendingCommitWatch(
                    read = {
                        reads++
                        if (reads == 1) gate.await()
                        PendingCommitRead.Known(null)
                    },
                    owns = { true },
                )
            repeat(3) { watch.requestRead() }
            val job = launch { watch.follow() }
            runCurrent()
            assertEquals(1, reads)
            repeat(3) { watch.requestRead() }
            gate.complete(Unit)
            runCurrent()
            assertEquals(2, reads)
            advanceTimeBy(3_600_000L)
            runCurrent()
            assertEquals(2, reads)
            job.cancelAndJoin()
        }

    /** Native Sending remains on a fixed cadence even long after its first attempted publication. */
    @Test
    fun sendingNeverFallsIntoAOneSecondSpinAndStuckUsesSixtySeconds() =
        runTest {
            var state = GroupPendingCommitStateFfi.SENDING
            var reads = 0
            val watch =
                GroupPendingCommitWatch({
                    reads++
                    PendingCommitRead.Known(pendingCommitFixture(state))
                }, { true })
            val job = launch { watch.follow() }
            runCurrent()
            advanceTimeBy(15_000L - 1)
            runCurrent()
            assertEquals(1, reads)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, reads)
            state = GroupPendingCommitStateFfi.STUCK
            watch.requestRead()
            runCurrent()
            assertEquals(3, reads)
            advanceTimeBy(60_000L - 1)
            runCurrent()
            assertEquals(3, reads)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(4, reads)
            job.cancelAndJoin()
        }

    /** Every upkeep and departure kind stays event-driven, including MDK's admin step-down leave. */
    @Test
    fun hiddenAndAbsentStatesNeverPoll() =
        runTest {
            val hidden = listOf(null, "leave", "step_down_and_leave", "disband") + UPKEEP_INTENT_KINDS
            val records =
                listOf(null) +
                    hidden.flatMap { kind ->
                        GroupPendingCommitStateFfi.entries.map { pendingCommitFixture(it, kind) }
                    }
            for (record in records) {
                var reads = 0
                val watch =
                    GroupPendingCommitWatch({
                        reads++
                        PendingCommitRead.Known(record)
                    }, { true })
                val job = launch { watch.follow() }
                runCurrent()
                advanceTimeBy(3_600_000L)
                runCurrent()
                assertEquals("hidden kind ${record?.intentKind} polled", 1, reads)
                assertNull(groupPendingCommitNotice(watch.pending))
                watch.requestRead()
                runCurrent()
                assertEquals(2, reads)
                job.cancelAndJoin()
            }
        }

    /** Each resumed lifecycle gets one fresh read, including when a wake was queued while stopped. */
    @Test
    fun restartReadsOnceAndCancellationStopsTimedReads() =
        runTest {
            var reads = 0
            val watch =
                GroupPendingCommitWatch({
                    reads++
                    PendingCommitRead.Known(pendingCommitFixture())
                }, { true })
            val first = launch { watch.follow() }
            runCurrent()
            first.cancelAndJoin()
            watch.requestRead()
            advanceTimeBy(3_600_000L)
            runCurrent()
            assertEquals(1, reads)
            val second = launch { watch.follow() }
            runCurrent()
            assertEquals(2, reads)
            second.cancelAndJoin()
        }

    /** User-requested changes render solely from the native state, without a refusal suppression input. */
    @Test
    fun userChangesShowBothNativeStates() {
        val kinds =
            listOf("update_group_data", "invite", "remove_members", "enable_account_devices", "enable_disbanding")
        for (kind in kinds) {
            assertEquals(
                GroupPendingCommitNoticeKind.Sending,
                groupPendingCommitNotice(pendingCommitFixture(kind = kind)),
            )
            assertEquals(
                GroupPendingCommitNoticeKind.Stuck,
                groupPendingCommitNotice(pendingCommitFixture(GroupPendingCommitStateFfi.STUCK, kind)),
            )
        }
    }
}

/** A local native answer with no routing details; its old timestamp must never determine host polling. */
internal fun pendingCommitFixture(
    state: GroupPendingCommitStateFfi = GroupPendingCommitStateFfi.SENDING,
    kind: String? = "update_group_data",
    groupId: String = "ab",
): GroupPendingCommitFfi =
    GroupPendingCommitFfi(
        groupIdHex = groupId,
        commitIdHex = "cd",
        queuedIntentIdHex = null,
        intentKind = kind,
        firstAttemptAt = 1uL,
        state = state,
        unconfirmedRelayUrls = emptyList(),
        owedRelayUrls = emptyList(),
        refusedRelays = emptyList(),
        relayCount = 0u,
    )
