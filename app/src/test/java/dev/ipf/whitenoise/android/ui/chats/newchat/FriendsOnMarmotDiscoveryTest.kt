package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FriendsOnMarmotDiscoveryTest {
    @Test
    fun pagesPastOneHundredAndListsOnlyReadyFollows() =
        runTest {
            val rows = List(250) { row(it, if (it % 3 == 0) READY else NOT_FOUND, checkedAt = 1uL) }
            val reader = FakeReader(rows)
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val state = discovery.state.value
            assertEquals(listOf(null, "100", "200"), reader.pageCursors)
            assertEquals(FriendsOnMarmotPhase.Done, state.phase)
            assertEquals(250, state.total)
            assertEquals(250, state.checked)
            assertEquals(rows.filter { it.state == READY }.map { it.accountIdHex }, state.readyIds)
            assertEquals(0, reader.refreshes)
        }

    @Test
    fun truncatedRefreshContinuesAfterTheCadenceGap() =
        runTest {
            val reader = FakeReader(List(150) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = { call ->
                val checked = now()
                reader.rows =
                    reader.rows.mapIndexed { index, row ->
                        if (index < 100 * call) row.copy(state = READY, checkedAt = checked) else row
                    }
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE, truncated = call == 1)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            assertEquals(1, reader.refreshes)
            assertEquals(FriendsOnMarmotPhase.Waiting, discovery.state.value.phase)
            assertEquals(100, discovery.state.value.checked)
            assertEquals(100, discovery.state.value.readyIds.size)

            advanceTimeBy(TIMING.roundGapMillis + 1)
            assertEquals(2, reader.refreshes)
            advanceUntilIdle()
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(150, discovery.state.value.readyIds.size)
        }

    @Test
    fun roundsStopAtTheCapWhenFollowsStayUnchecked() =
        runTest {
            val reader = FakeReader(List(50) { row(it, UNKNOWN, checkedAt = null) })
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            assertEquals(followAvailabilityRoundCap(50), reader.refreshes)
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(0, discovery.state.value.checked)
            assertEquals(50, discovery.state.value.unchecked)
            assertEquals(50, discovery.state.value.missing)
        }

    @Test
    fun throttledRefreshRetriesWithoutUsingARound() =
        runTest {
            val reader = FakeReader(List(3) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = { call ->
                if (call <= 2) {
                    status(FollowAvailabilityRefreshPhaseFfi.THROTTLED)
                } else {
                    val checked = now()
                    reader.rows = reader.rows.map { it.copy(state = READY, checkedAt = checked) }
                    status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
                }
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            assertEquals(FriendsOnMarmotPhase.Checking, discovery.state.value.phase)
            advanceUntilIdle()

            assertEquals(3, reader.refreshes)
            assertEquals(2 * TIMING.throttleRetryMillis, testScheduler.currentTime)
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(3, discovery.state.value.readyIds.size)
        }

    @Test
    fun partialRefreshCountsFollowsThatFailedThisVisit() =
        runTest {
            val reader = FakeReader(List(5) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = {
                val checked = now()
                reader.rows =
                    reader.rows.mapIndexed { index, row ->
                        row.copy(state = if (index < 2) UNKNOWN else READY, checkedAt = checked)
                    }
                status(FollowAvailabilityRefreshPhaseFfi.PARTIAL)
            }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val state = discovery.state.value
            assertEquals(FriendsOnMarmotPhase.Done, state.phase)
            assertEquals(2, state.failed)
            assertEquals(5, state.checked)
            assertEquals(3, state.readyIds.size)
            assertEquals(1, reader.refreshes)
        }

    @Test
    fun hostErrorKeepsCachedReadyFollowsAndOffersRetry() =
        runTest {
            val reader = FakeReader(listOf(row(0, READY, checkedAt = 1uL), row(1, UNKNOWN, checkedAt = null)))
            reader.onRefresh = { throw MarmotKitException.Runtime("sqlite busy") }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val state = discovery.state.value
            assertEquals(FriendsOnMarmotPhase.Failed, state.phase)
            assertEquals(listOf(hex(0)), state.readyIds)
            assertNotNull(state.error)
            assertTrue(state.error!!.retryable)

            reader.onRefresh = { status(FollowAvailabilityRefreshPhaseFfi.COMPLETE) }
            discovery.start()
            runCurrent()
            assertNull(discovery.state.value.error)
        }

    @Test
    fun stopCancelsTheRunningRefreshAndDropsLateResults() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 7uL)
                withContext(NonCancellable) { gate.await() }
                reader.rows = listOf(row(0, READY, checkedAt = now()))
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            assertEquals(1, reader.refreshes)
            discovery.stop()
            runCurrent()
            assertEquals(listOf(7uL), reader.cancelled)

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(FriendsOnMarmotPhase.Idle, discovery.state.value.phase)
            assertEquals(emptyList<String>(), discovery.state.value.readyIds)
            assertEquals(1, reader.refreshes)
        }

    @Test
    fun stopAfterTheRefreshEndedCancelsNothing() =
        runTest {
            val reader = FakeReader(listOf(row(0, READY, checkedAt = 1uL)))
            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 9uL)
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()
            discovery.stop()
            advanceUntilIdle()

            assertTrue(reader.cancelled.isEmpty())
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(listOf(hex(0)), discovery.state.value.readyIds)
        }

    /**
     * Counts come from the rows, so a recheck of a follow already counted is not counted twice. A round's progress
     * rereads them at most every rowRereadMillis; a new ready follow rereads them at once.
     */
    @Test
    fun pollingRereadsRowsForNewReadyFollowsAndThrottlesProgressReads() =
        runTest {
            val reader =
                FakeReader(
                    listOf(
                        row(0, NOT_FOUND, checkedAt = 1uL, freshUntil = ULong.MAX_VALUE),
                        row(1, NOT_FOUND, checkedAt = 1uL, freshUntil = ULong.MAX_VALUE),
                        row(2, UNKNOWN, checkedAt = null),
                    ),
                )
            val running = FollowAvailabilityRefreshPhaseFfi.RUNNING
            reader.statusValue =
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE, operationId = 5uL, completed = 3u, ready = 3u)
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                gate.await()
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            val reads = reader.pageCursors.size
            assertEquals(2, discovery.state.value.checked)
            advanceTimeBy(TIMING.rowRereadMillis + 1)
            assertEquals("the earlier operation's counts are not this round's", reads, reader.pageCursors.size)

            // MDK rechecks a follow already counted while the unchecked one is still running.
            reader.statusValue = status(running, operationId = 6uL, completed = 1u)
            advanceTimeBy(TIMING.pollMillis)
            assertEquals(reads + 1, reader.pageCursors.size)
            assertEquals(2, discovery.state.value.checked)

            // Within six seconds of that read, more progress alone does not page the rows again.
            reader.statusValue = status(running, operationId = 6uL, completed = 2u)
            advanceTimeBy(TIMING.pollMillis)
            assertEquals(reads + 1, reader.pageCursors.size)

            // A new ready follow rereads at once, and a failed reread is retried on the next poll.
            reader.rows = listOf(reader.rows[0], reader.rows[1], row(2, READY, checkedAt = now()))
            reader.statusValue = status(running, operationId = 6uL, completed = 2u, ready = 1u)
            reader.pageFailure = MarmotKitException.Runtime("offline")
            val attempts = reader.pageAttempts
            advanceTimeBy(TIMING.pollMillis)
            assertEquals(attempts + 1, reader.pageAttempts)
            assertEquals(emptyList<String>(), discovery.state.value.readyIds)
            reader.pageFailure = null
            advanceTimeBy(TIMING.pollMillis)
            assertEquals("a failed reread is retried", listOf(hex(2)), discovery.state.value.readyIds)
            assertEquals(3, discovery.state.value.checked)
            assertEquals(FriendsOnMarmotPhase.Checking, discovery.state.value.phase)
            discovery.stop()
        }

    @Test
    fun noFollowsFinishesWithoutRefreshing() =
        runTest {
            val reader = FakeReader(emptyList())
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val state = discovery.state.value
            assertTrue(state.loaded)
            assertEquals(0, state.total)
            assertEquals(FriendsOnMarmotPhase.Done, state.phase)
            assertEquals(0, reader.refreshes)
        }

    @Test
    fun loadRereadsCachedRowsWithoutRefreshing() =
        runTest {
            val reader = FakeReader(listOf(row(0, READY, checkedAt = 1uL), row(1, UNKNOWN, checkedAt = null)))
            val discovery = discovery(reader)

            discovery.load()
            advanceUntilIdle()
            assertEquals(listOf(hex(0)), discovery.state.value.readyIds)
            assertEquals(FriendsOnMarmotPhase.Idle, discovery.state.value.phase)

            reader.rows = reader.rows + row(2, READY, checkedAt = 1uL)
            discovery.load()
            advanceUntilIdle()

            val state = discovery.state.value
            assertTrue(state.loaded)
            assertEquals(3, state.total)
            assertEquals(listOf(hex(0), hex(2)), state.readyIds)
            assertEquals(2, reader.pageCursors.size)
            assertEquals(0, reader.refreshes)
        }

    @Test
    fun loadAfterAVisitKeepsItsPhaseAndIsDeferredWhileOneRuns() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                gate.await()
                reader.rows = listOf(row(0, READY, checkedAt = now()))
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            val reads = reader.pageCursors.size
            discovery.load()
            runCurrent()
            assertEquals(reads, reader.pageCursors.size)

            gate.complete(Unit)
            advanceUntilIdle()
            reader.rows = reader.rows + row(1, NOT_FOUND, checkedAt = now())
            discovery.load()
            advanceUntilIdle()

            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(2, discovery.state.value.total)
            assertEquals(0, discovery.state.value.missing)
        }

    @Test
    fun loadFailureLeavesTheEntryUnread() =
        runTest {
            val reader = FakeReader(emptyList())
            reader.pageFailure = IllegalArgumentException("runtime not ready")
            val discovery = discovery(reader)

            discovery.load()
            advanceUntilIdle()

            assertFalse(discovery.state.value.loaded)
            assertNull(discovery.state.value.error)
        }

    @Test
    fun throttleBudgetResetsAfterACompletedRound() =
        runTest {
            val reader = FakeReader(List(150) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = { call ->
                when (call) {
                    in 1..6, 8, 9 -> status(FollowAvailabilityRefreshPhaseFfi.THROTTLED)
                    else -> {
                        val checked = now()
                        val upTo = if (call == 7) 100 else 150
                        reader.rows =
                            reader.rows.mapIndexed { index, row ->
                                if (index < upTo) row.copy(state = READY, checkedAt = checked) else row
                            }
                        status(FollowAvailabilityRefreshPhaseFfi.COMPLETE, truncated = call == 7)
                    }
                }
            }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            assertEquals(10, reader.refreshes)
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(150, discovery.state.value.readyIds.size)
            assertEquals(0, discovery.state.value.missing)
        }

    @Test
    fun exhaustedThrottleEndsIncompleteWithTheUncheckedCount() =
        runTest {
            val reader = FakeReader(List(3) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = { status(FollowAvailabilityRefreshPhaseFfi.THROTTLED) }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val budgetRetries = (TIMING.throttleBudgetMillis / TIMING.throttleRetryMillis).toInt()
            assertEquals(budgetRetries + 1, reader.refreshes)
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(3, discovery.state.value.unchecked)
            assertEquals(3, discovery.state.value.missing)
        }

    @Test
    fun cancelledRefreshRetriesAtOnceWithoutUsingARound() =
        runTest {
            val reader = FakeReader(List(2) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = { call ->
                if (call == 1) {
                    status(FollowAvailabilityRefreshPhaseFfi.CANCELLED)
                } else {
                    val checked = now()
                    reader.rows = reader.rows.map { it.copy(state = READY, checkedAt = checked) }
                    status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
                }
            }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            assertEquals(2, reader.refreshes)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(2, discovery.state.value.readyIds.size)
        }

    @Test
    fun repeatedCancelledRefreshesAreBounded() =
        runTest {
            val reader = FakeReader(List(2) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = { status(FollowAvailabilityRefreshPhaseFfi.CANCELLED) }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            assertEquals(3, reader.refreshes)
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(2, discovery.state.value.unchecked)
        }

    @Test
    fun failedRefreshPublishesCommittedRowsAndOffersRetry() =
        runTest {
            val reader = FakeReader(List(2) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = {
                reader.rows = listOf(row(0, READY, checkedAt = now()), reader.rows[1])
                status(FollowAvailabilityRefreshPhaseFfi.FAILED)
            }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val state = discovery.state.value
            assertEquals(FriendsOnMarmotPhase.Failed, state.phase)
            assertEquals(listOf(hex(0)), state.readyIds)
            assertTrue(state.error!!.retryable)
        }

    @Test
    fun tryAgainInTheSameSecondStillAsksMdk() =
        runTest {
            val reader = FakeReader(List(2) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = {
                val checked = now()
                reader.rows = reader.rows.map { it.copy(checkedAt = checked) }
                status(FollowAvailabilityRefreshPhaseFfi.PARTIAL)
            }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()
            assertEquals(2, discovery.state.value.failed)
            assertEquals(1, reader.refreshes)

            discovery.start()
            advanceUntilIdle()

            assertEquals(0L, testScheduler.currentTime)
            assertEquals(2, reader.refreshes)
            assertEquals(2, discovery.state.value.failed)
        }

    @Test
    fun summaryTellsFailuresFromExpiredEvidence() {
        val start = 100L
        val rows =
            listOf(
                row(0, UNKNOWN, checkedAt = 100uL),
                row(1, UNKNOWN, checkedAt = 100uL, freshUntil = 99uL, eventId = "kp"),
                row(2, UNKNOWN, checkedAt = 99uL),
                row(3, UNKNOWN, checkedAt = null),
                row(4, READY, checkedAt = 50uL, freshUntil = 500uL, eventId = "kp"),
                row(5, NOT_FOUND, checkedAt = 100uL, freshUntil = 200uL),
            )

        val summary = summarizeFollowAvailability(rows, start)

        assertEquals(1, summary.failed)
        assertEquals(3, summary.needsCheck)
        assertEquals(listOf(hex(4)), summary.readyIds)
    }

    @Test
    fun leavingBeforeMdkAdmitsTheRefreshCancelsItOnceRunning() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                withContext(NonCancellable) { gate.await() }
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            assertEquals(1, reader.refreshes)
            discovery.stop()
            runCurrent()
            assertTrue(reader.cancelled.isEmpty())

            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 8uL)
            advanceTimeBy(500)
            assertEquals(listOf(8uL), reader.cancelled)
            gate.complete(Unit)
        }

    @Test
    fun cleanupStopsOnceAnotherOperationHasEnded() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.COMPLETE, operationId = 4uL)
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                withContext(NonCancellable) { gate.await() }
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            discovery.stop()
            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.COMPLETE, operationId = 5uL)
            val reads = reader.statusReads
            advanceUntilIdle()

            assertTrue(reader.cancelled.isEmpty())
            assertEquals(reads + 1, reader.statusReads)
            gate.complete(Unit)
        }

    @Test
    fun aNewScreenWaitsForTheEarlierScreensCancel() =
        runTest {
            val pending = mutableMapOf<String, Job>()
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            val refreshGate = CompletableDeferred<Unit>()
            val cancelGate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 7uL)
                withContext(NonCancellable) { refreshGate.await() }
                status(FollowAvailabilityRefreshPhaseFfi.CANCELLED)
            }
            reader.onCancel = { cancelGate.await() }
            val first = discovery(reader, pending)
            val second = discovery(reader, pending)

            first.start()
            runCurrent()
            first.stop()
            second.start()
            runCurrent()
            assertEquals(listOf(7uL), reader.cancelled)
            assertEquals(1, reader.refreshes)

            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.CANCELLED, operationId = 7uL)
            cancelGate.complete(Unit)
            runCurrent()
            assertEquals(2, reader.refreshes)
            refreshGate.complete(Unit)
            second.stop()
        }

    @Test
    fun stopBeforeAnyRefreshCancelsNothing() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            val discovery = discovery(reader)

            discovery.start()
            discovery.stop()
            advanceUntilIdle()

            assertEquals(0, reader.refreshes)
            assertEquals(0, reader.statusReads)
            assertEquals(FriendsOnMarmotPhase.Idle, discovery.state.value.phase)
        }

    /** Visits and cleanup run in the test scope, so advancing the scheduler drives them and the test awaits them. */
    @Test
    fun thrownRefreshFailurePublishesCommittedRows() =
        runTest {
            val reader = FakeReader(List(2) { row(it, UNKNOWN, checkedAt = null) })
            reader.onRefresh = {
                reader.rows = listOf(row(0, READY, checkedAt = now()), reader.rows[1])
                throw MarmotKitException.Runtime("relay unreachable")
            }
            val discovery = discovery(reader)

            discovery.start()
            advanceUntilIdle()

            val state = discovery.state.value
            assertEquals(FriendsOnMarmotPhase.Failed, state.phase)
            assertEquals(listOf(hex(0)), state.readyIds)
            assertTrue(state.error!!.retryable)
        }

    @Test
    fun newerLoadReplacesAReadThatCapturedOldRows() =
        runTest {
            val reader = FakeReader(listOf(row(0, READY, checkedAt = 1uL)))
            val gate = CompletableDeferred<Unit>()
            reader.onPage = { captured ->
                gate.await()
                captured
            }
            val discovery = discovery(reader)

            discovery.load()
            runCurrent()
            reader.onPage = { it }
            reader.rows = emptyList()
            discovery.load()
            advanceUntilIdle()
            gate.complete(Unit)
            advanceUntilIdle()

            assertTrue(discovery.state.value.loaded)
            assertEquals(0, discovery.state.value.total)
        }

    @Test
    fun loadDuringAVisitRereadsWhenTheVisitEnds() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                gate.await()
                reader.rows = listOf(row(0, READY, checkedAt = now()))
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)
            var unfollowed = false
            reader.onPage = { captured ->
                if (unfollowed && discovery.state.value.phase == FriendsOnMarmotPhase.Done) emptyList() else captured
            }

            discovery.start()
            runCurrent()
            unfollowed = true
            discovery.load()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(0, discovery.state.value.total)
        }

    @Test
    fun backDuringTheDeferredRereadStartsItAgain() =
        runTest {
            val reader = FakeReader(listOf(row(0, UNKNOWN, checkedAt = null)))
            reader.onRefresh = {
                reader.rows = listOf(row(0, READY, checkedAt = now()))
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val refreshGate = CompletableDeferred<Unit>()
            val readGate = CompletableDeferred<Unit>()
            val discovery = discovery(reader)
            val inner = reader.onRefresh
            reader.onRefresh = { call ->
                refreshGate.await()
                inner(call)
            }
            var unfollowed = false
            var held = false
            reader.onPage = { captured ->
                if (unfollowed && discovery.state.value.phase == FriendsOnMarmotPhase.Done) {
                    if (!held) {
                        held = true
                        readGate.await()
                    }
                    emptyList()
                } else {
                    captured
                }
            }

            discovery.start()
            runCurrent()
            unfollowed = true
            discovery.load()
            refreshGate.complete(Unit)
            runCurrent()
            assertTrue(held)
            discovery.stop()
            advanceUntilIdle()

            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertEquals(0, discovery.state.value.total)
        }

    @Test
    fun stopDuringARereadStartsItAgain() =
        runTest {
            val reader = FakeReader(listOf(row(0, READY, checkedAt = 1uL)))
            val gate = CompletableDeferred<Unit>()
            reader.onPage = { captured ->
                gate.await()
                captured
            }
            val discovery = discovery(reader)

            discovery.load()
            runCurrent()
            reader.onPage = { it }
            reader.rows = reader.rows + row(1, READY, checkedAt = 1uL)
            discovery.stop()
            advanceUntilIdle()

            assertEquals(2, discovery.state.value.total)
            assertEquals(listOf(hex(0), hex(1)), discovery.state.value.readyIds)
        }

    private fun TestScope.discovery(
        reader: FakeReader,
        pending: MutableMap<String, Job> = mutableMapOf(),
    ): FriendsOnMarmotDiscovery {
        val clock = { BASE_SECONDS + testScheduler.currentTime / 1_000 }
        nowSource = clock
        val cleanup = FollowAvailabilityCleanup(this, "account", pending)
        return FriendsOnMarmotDiscovery(reader, this, cleanup, clock, TIMING)
    }

    private var nowSource: () -> Long = { BASE_SECONDS }

    private fun now(): ULong = nowSource().toULong()

    private class FakeReader(
        var rows: List<FollowAvailabilityFfi>,
    ) : FollowAvailabilityReader {
        val pageCursors = mutableListOf<String?>()
        val cancelled = mutableListOf<ULong>()
        var refreshes = 0
        var statusReads = 0
        var pageAttempts = 0
        var onCancel: suspend () -> Unit = {}

        /** Receives the rows a page read captured and returns the rows it reports. */
        var onPage: suspend (List<FollowAvailabilityFfi>) -> List<FollowAvailabilityFfi> = { it }
        var pageFailure: Exception? = null
        var statusValue = status(FollowAvailabilityRefreshPhaseFfi.IDLE)
        var onRefresh: suspend (Int) -> FollowAvailabilityRefreshStatusFfi = {
            status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
        }

        override suspend fun page(
            after: String?,
            limit: UInt,
        ): FollowAvailabilityPageFfi {
            pageAttempts++
            pageFailure?.let { throw it }
            pageCursors += after
            val visible = onPage(rows)
            val start = after?.toInt() ?: 0
            val end = minOf(visible.size, start + limit.toInt())
            return FollowAvailabilityPageFfi(visible.subList(start, end), end.takeIf { it < visible.size }?.toString())
        }

        override suspend fun status(): FollowAvailabilityRefreshStatusFfi {
            statusReads++
            return statusValue
        }

        override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi = onRefresh(++refreshes)

        override suspend fun cancel(operationId: ULong): Boolean {
            cancelled += operationId
            onCancel()
            return true
        }
    }

    private companion object {
        const val BASE_SECONDS = 1_800_000_000L
        val TIMING = FriendsOnMarmotTiming()
        val READY = FollowAvailabilityStateFfi.READY
        val UNKNOWN = FollowAvailabilityStateFfi.UNKNOWN
        val NOT_FOUND = FollowAvailabilityStateFfi.NOT_FOUND

        fun hex(index: Int) = index.toString(16).padStart(64, '0')

        fun row(
            index: Int,
            state: FollowAvailabilityStateFfi,
            checkedAt: ULong?,
            freshUntil: ULong? = null,
            eventId: String? = null,
        ) = FollowAvailabilityFfi(
            hex(index),
            state,
            checkedAt,
            freshUntil,
            eventId,
            FollowAvailabilitySourceFfi.NETWORK,
        )

        fun status(
            phase: FollowAvailabilityRefreshPhaseFfi,
            truncated: Boolean = false,
            operationId: ULong? = null,
            completed: UInt = 0u,
            ready: UInt = 0u,
        ) = FollowAvailabilityRefreshStatusFfi(operationId, phase, completed, completed, ready, 0u, 0u, 0u, truncated)
    }
}
