package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class FriendsOnMarmotContinuationTest : FriendsOnMarmotDiscoveryFixture() {
    /** A plain cache reload inherits the unfinished restoration and publishes the rows with completion. */
    @Test
    fun completedReceiptWaitsForCachedReadyRowsEvenWhenAnotherLoadReplacesTheRead() =
        runTest {
            val page = CompletableDeferred<Unit>()
            val reader = FakeReader(listOf(row(1, READY, checkedAt = BASE_SECONDS.toULong() + 1uL)))
            reader.onPage = { rows ->
                page.await()
                rows
            }
            val discovery = discovery(reader)

            discovery.restore(FriendsOnMarmotRequest("completed", BASE_SECONDS, FriendsOnMarmotRequestPhase.Done))
            runCurrent()
            assertEquals(FriendsOnMarmotPhase.Loading, discovery.state.value.phase)
            assertFalse(discovery.state.value.loaded)
            discovery.load()
            runCurrent()
            assertEquals(2, reader.pageAttempts)
            assertEquals(FriendsOnMarmotPhase.Loading, discovery.state.value.phase)

            page.complete(Unit)
            runCurrent()
            assertEquals(FriendsOnMarmotPhase.Done, discovery.state.value.phase)
            assertTrue(discovery.state.value.loaded)
            assertEquals(listOf(hex(1)), discovery.state.value.readyIds)
            assertEquals(0, reader.refreshes)
        }

    /** Cache failure keeps a restored terminal receipt from looking like a successful empty check. */
    @Test
    fun completedReceiptWithAnUnreadableCacheOffersRetry() =
        runTest {
            val page = CompletableDeferred<Unit>()
            val reader = FakeReader(listOf(row(1, READY, checkedAt = BASE_SECONDS.toULong() + 1uL)))
            reader.onPage = {
                page.await()
                error("cache unavailable")
            }
            val discovery = discovery(reader)

            discovery.restore(FriendsOnMarmotRequest("completed", BASE_SECONDS, FriendsOnMarmotRequestPhase.Done))
            runCurrent()
            assertEquals(FriendsOnMarmotPhase.Loading, discovery.state.value.phase)
            assertFalse(discovery.state.value.loaded)

            page.complete(Unit)
            runCurrent()
            assertEquals(FriendsOnMarmotPhase.Failed, discovery.state.value.phase)
            assertNotNull(discovery.state.value.error)
            assertFalse(discovery.state.value.loaded)
            assertEquals(0, reader.refreshes)
        }

    /** A cold worker recovers cached progress and leaves a previously completed failure for explicit retry. */
    @Test
    fun processRestorationPublishesCachedProgressWithTheOriginalRequestTime() =
        runTest {
            val checkedAt = BASE_SECONDS.toULong() + 1uL
            val reader = FakeReader(listOf(row(1, READY, checkedAt), row(2, UNKNOWN, checkedAt)))
            val ready = ReadyPeopleSource("account", ownAccountIdHex = null)
            val restored = discovery(reader, readyPeople = ready)
            assertEquals(FriendsOnMarmotPhase.Done, restored.runScheduled(BASE_SECONDS, resuming = true).phase)
            assertEquals(0, reader.refreshes)
            assertEquals(1, restored.state.value.failed)
            assertEquals(0, restored.state.value.unchecked)
            assertTrue(ready.people.contains(hex(1)))
        }

    /** Model a constraint stop while native work is held, then let the same receipt resume. */
    @Test
    fun networkStopCancelsTheExactNativeOperationBeforeTheSameRequestResumes() =
        runTest {
            val reader = FakeReader(listOf(row(1, UNKNOWN, checkedAt = null)))
            val cancelGate = CompletableDeferred<Unit>()
            reader.onCancel = { cancelGate.await() }
            reader.onRefresh = { attempt ->
                if (attempt == 1) {
                    reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.RUNNING, operationId = 7uL)
                    awaitCancellation()
                }
                reader.rows = listOf(row(1, READY, checkedAt = now()))
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE, operationId = 8uL)
            }
            val discovery = discovery(reader)
            val first = async { discovery.runScheduled(BASE_SECONDS, resuming = false) }
            runCurrent()
            first.cancelAndJoin()
            runCurrent()
            assertEquals(listOf(7uL), reader.cancelled)
            assertEquals(FriendsOnMarmotPhase.Waiting, discovery.state.value.phase)

            val resumed = async { discovery.runScheduled(BASE_SECONDS, resuming = true) }
            runCurrent()
            assertEquals(1, reader.refreshes)
            reader.statusValue = status(FollowAvailabilityRefreshPhaseFfi.CANCELLED, operationId = 7uL)
            cancelGate.complete(Unit)
            assertEquals(FriendsOnMarmotPhase.Done, resumed.await().phase)
            assertEquals(2, reader.refreshes)
            assertEquals(listOf(hex(1)), discovery.state.value.readyIds)
        }

    @Test
    fun retiredDiscoveryRejectsAWorkerRetry() =
        runTest {
            val reader = FakeReader(listOf(row(1, UNKNOWN, checkedAt = null)))
            val discovery = discovery(reader)
            discovery.retire()
            assertEquals(FriendsOnMarmotPhase.Idle, discovery.runScheduled(BASE_SECONDS, resuming = true).phase)
            assertEquals(0, reader.pageAttempts)
            assertEquals(0, reader.refreshes)
        }
}
