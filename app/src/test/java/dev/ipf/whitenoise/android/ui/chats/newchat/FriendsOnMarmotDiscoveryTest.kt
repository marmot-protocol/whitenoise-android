package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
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
            assertEquals(2 * TIMING.throttleRetryMillis, currentTime)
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
                withContext(NonCancellable) { gate.await() }
                reader.rows = listOf(row(0, READY, checkedAt = now()))
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 7uL)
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
            assertTrue(discovery.state.value.readyIds.isEmpty())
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

    @Test
    fun pollingPublishesRowsWhileTheRefreshRuns() =
        runTest {
            val reader = FakeReader(List(2) { row(it, UNKNOWN, checkedAt = null) })
            val gate = CompletableDeferred<Unit>()
            reader.onRefresh = {
                reader.rows = listOf(row(0, READY, checkedAt = now()), reader.rows[1])
                gate.await()
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val discovery = discovery(reader)

            discovery.start()
            runCurrent()
            assertTrue(discovery.state.value.readyIds.isEmpty())
            advanceTimeBy(TIMING.pollMillis + 1)
            assertEquals(listOf(hex(0)), discovery.state.value.readyIds)
            assertEquals(1, discovery.state.value.checked)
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
    fun loadReadsCachedRowsOnceWithoutRefreshing() =
        runTest {
            val reader = FakeReader(listOf(row(0, READY, checkedAt = 1uL), row(1, UNKNOWN, checkedAt = null)))
            val discovery = discovery(reader)

            discovery.load()
            advanceUntilIdle()
            discovery.load()
            advanceUntilIdle()

            val state = discovery.state.value
            assertTrue(state.loaded)
            assertEquals(FriendsOnMarmotPhase.Idle, state.phase)
            assertEquals(listOf(hex(0)), state.readyIds)
            assertEquals(1, reader.pageCursors.size)
            assertEquals(0, reader.refreshes)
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

    private fun TestScope.discovery(reader: FakeReader): FriendsOnMarmotDiscovery {
        val clock = { BASE_SECONDS + currentTime / 1_000 }
        nowSource = clock
        return FriendsOnMarmotDiscovery(reader, backgroundScope, backgroundScope, clock, TIMING)
    }

    private var nowSource: () -> Long = { BASE_SECONDS }

    private fun now(): ULong = nowSource().toULong()

    private class FakeReader(
        var rows: List<FollowAvailabilityFfi>,
    ) : FollowAvailabilityReader {
        val pageCursors = mutableListOf<String?>()
        val cancelled = mutableListOf<ULong>()
        var refreshes = 0
        var pageFailure: Exception? = null
        var statusValue = status(FollowAvailabilityRefreshPhaseFfi.IDLE)
        var onRefresh: suspend (Int) -> FollowAvailabilityRefreshStatusFfi = {
            status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
        }

        override suspend fun page(
            after: String?,
            limit: UInt,
        ): FollowAvailabilityPageFfi {
            pageFailure?.let { throw it }
            pageCursors += after
            val start = after?.toInt() ?: 0
            val end = minOf(rows.size, start + limit.toInt())
            return FollowAvailabilityPageFfi(rows.subList(start, end), end.takeIf { it < rows.size }?.toString())
        }

        override suspend fun status(): FollowAvailabilityRefreshStatusFfi = statusValue

        override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi = onRefresh(++refreshes)

        override suspend fun cancel(operationId: ULong): Boolean {
            cancelled += operationId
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
        ) = FollowAvailabilityFfi(hex(index), state, checkedAt, null, null, FollowAvailabilitySourceFfi.NETWORK)

        fun status(
            phase: FollowAvailabilityRefreshPhaseFfi,
            truncated: Boolean = false,
            operationId: ULong? = null,
        ) = FollowAvailabilityRefreshStatusFfi(operationId, phase, 0u, 0u, 0u, 0u, 0u, 0u, truncated)
    }
}
