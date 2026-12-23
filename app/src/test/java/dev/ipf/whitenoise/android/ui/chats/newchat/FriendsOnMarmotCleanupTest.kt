package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Account teardown cancels MDK's refresh once, and a replacement owner waits until that cancel settles. */
internal class FriendsOnMarmotCleanupTest : FriendsOnMarmotDiscoveryFixture() {
    @Test fun retiringCancelsTheRunningRefreshAndDropsLateResults() =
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
            discovery.retire()
            runCurrent()
            assertEquals(listOf(7uL), reader.cancelled)
            gate.complete(Unit)
            advanceUntilIdle()
            discovery.enter()
            discovery.start()
            advanceUntilIdle()
            assertEquals(FriendsOnMarmotPhase.Idle, discovery.state.value.phase)
            assertEquals(emptyList<String>(), discovery.state.value.readyIds)
            assertEquals(1, reader.refreshes)
        }

    @Test fun stopAfterTheRefreshEndedCancelsNothing() =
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

    @Test fun retiringBeforeMdkAdmitsTheRefreshCancelsItOnceRunning() =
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
            discovery.retire()
            runCurrent()
            assertTrue(reader.cancelled.isEmpty())
            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 8uL)
            advanceTimeBy(500)
            assertEquals(listOf(8uL), reader.cancelled)
            gate.complete(Unit)
        }

    @Test fun cleanupStopsOnceAnotherOperationHasEnded() =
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

    @Test fun aReplacementOwnerWaitsForTheEarlierOwnersCancel() =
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
            first.retire()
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

    @Test fun stopBeforeAnyRefreshCancelsNothing() =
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
}
