package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatsControllerMemberPageFallbackTest {
    @Test
    fun failedPageUsesEightReadCeilingAndOneReadPerGroupPerGeneration() =
        runTest {
            val groupIds = (0 until 12).map { "group-$it" }
            val attempts = mutableMapOf<String, Int>()
            val release = CompletableDeferred<Unit>()
            var active = 0
            var maxActive = 0
            val pending =
                async {
                    loadFirstFrameMemberFallback(groupIds + groupIds.take(3), 500L, 8, { currentTime }) { id ->
                        attempts[id] = attempts.getOrDefault(id, 0) + 1
                        maxActive = maxOf(maxActive, ++active)
                        try {
                            release.await()
                            id
                        } finally {
                            active -= 1
                        }
                    }
                }
            runCurrent()
            assertEquals(8, active)
            assertEquals(8, maxActive)
            release.complete(Unit)
            advanceUntilIdle()
            val batch = pending.await()
            assertEquals(groupIds.toSet(), batch.firstFrameResults.map { it.groupIdHex }.toSet())
            assertEquals(0, batch.remainingCount)
            assertEquals(groupIds.associateWith { 1 }, attempts)
        }

    @Test
    fun firstFrameCutsOffAt500MsAndKeepsUnresolvedFolderPending() =
        runTest {
            val (returned, lifecycle) =
                launchFallback(listOf("fast-a", "slow", "fast-b")) { id ->
                    delay(if (id == "slow") 800L else 100L)
                    id
                }
            runCurrent()
            advanceTimeBy(499L)
            runCurrent()
            assertFalse(returned.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            val firstFrame = returned.await()
            assertEquals(500L, currentTime)
            assertEquals(setOf("fast-a", "fast-b"), firstFrame.firstFrameResults.map { it.groupIdHex }.toSet())
            assertEquals(1, firstFrame.remainingCount)
            advanceTimeBy(300L)
            runCurrent()
            assertEquals("slow", firstFrame.remainingResults.receive().groupIdHex)
            lifecycle.cancelAndJoin()
        }

    @Test
    fun unfinishedFallbackReadsStopWithTheirLifecycle() =
        runTest {
            var cancelledReads = 0
            val (returned, lifecycle) =
                launchFallback(listOf("slow-a", "slow-b")) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelledReads += 1
                    }
                }
            runCurrent()
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(2, returned.await().remainingCount)
            lifecycle.cancelAndJoin()
            assertEquals(2, cancelledReads)
        }

    @Test
    fun cutoffBoundaryNeverLosesACompletedResult() =
        runTest {
            val (returned, lifecycle) =
                launchFallback(listOf("boundary")) {
                    delay(500L)
                    "boundary"
                }
            advanceTimeBy(500L)
            runCurrent()
            val batch = returned.await()
            assertEquals(1, batch.firstFrameResults.size + batch.remainingCount)
            if (batch.remainingCount == 1) assertEquals("boundary", batch.remainingResults.receive().groupIdHex)
            lifecycle.cancelAndJoin()
        }

    @Test
    fun lateFallbackPublishesOnlyForCurrentAccountAndGeneration() {
        assertTrue(generationCurrent())
        assertFalse(generationCurrent(currentAccount = "account-b"))
        assertFalse(generationCurrent(currentBindEpoch = 5L))
        assertFalse(generationCurrent(currentCacheEpoch = 10L))
        assertFalse(generationCurrent(lifecycleActive = false))
    }

    private fun TestScope.launchFallback(
        groupIds: List<String>,
        load: suspend (String) -> String,
    ): Pair<CompletableDeferred<FirstFrameMemberFallbackBatch<String>>, Job> {
        val returned = CompletableDeferred<FirstFrameMemberFallbackBatch<String>>()
        val lifecycle =
            launch {
                returned.complete(loadFirstFrameMemberFallback(groupIds, 500L, 8, { currentTime }, load))
                awaitCancellation()
            }
        return returned to lifecycle
    }

    private fun generationCurrent(
        currentAccount: String = "account-a",
        currentBindEpoch: Long = 4L,
        currentCacheEpoch: Long = 9L,
        lifecycleActive: Boolean = true,
    ) = initialMemberFallbackGenerationIsCurrent(
        expectedAccount = "account-a",
        expectedBindEpoch = 4L,
        expectedCacheEpoch = 9L,
        currentAccount = currentAccount,
        currentBindEpoch = currentBindEpoch,
        currentCacheEpoch = currentCacheEpoch,
        lifecycleActive = lifecycleActive,
    )
}
