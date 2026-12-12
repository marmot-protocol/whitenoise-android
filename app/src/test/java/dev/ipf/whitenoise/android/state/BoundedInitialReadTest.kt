package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BoundedInitialReadTest {
    @Test
    fun completedResourceTransfersToTheCallerWithinTheBudget() =
        runTest {
            var closed = false
            val resource = Any()
            assertSame(resource, boundedRead(1_000L, { resource }, closeLate = { closed = true }))
            assertEquals(false, closed)
        }

    @Test
    fun lateResourceIsClosedAfterTheCallerTimesOut() =
        runTest {
            val releaseRead = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            var closeCount = 0
            var timedOut = false
            val thrown =
                runCatching {
                    boundedRead(
                        budgetMillis = 10L,
                        read = {
                            releaseRead.await()
                            "subscription"
                        },
                        closeLate = {
                            closeCount += 1
                            closed.complete(Unit)
                        },
                        onTimeout = {
                            timedOut = true
                            throw ConversationInitialLoadTimeoutException()
                        },
                    )
                }.exceptionOrNull()
            assertTrue("expected the timeout branch to throw", thrown is ConversationInitialLoadTimeoutException)
            releaseRead.complete(Unit)
            closed.await()
            assertTrue(timedOut)
            assertEquals(1, closeCount)
        }

    @Test
    fun failedReadRethrowsTheOriginalError() =
        runTest {
            val boom = IllegalArgumentException("local read failed")
            val thrown = runCatching { boundedRead<Unit>(1_000L, { throw boom }) }.exceptionOrNull()
            assertSame(boom, thrown)
        }

    @Test
    fun successfulSubscriptionCannotLeaveAHangingInitialSnapshotUnbounded() =
        runTest {
            val subscription = boundedRead(1_000L, { "subscription" })
            val releaseSnapshot = CompletableDeferred<Unit>()
            val snapshotFinished = CompletableDeferred<Unit>()
            val snapshotRead =
                SingleFlightBoundedInitialSnapshotRead<String>(10L, StandardTestDispatcher(testScheduler))
            assertEquals("subscription", subscription)
            val thrown =
                runCatching {
                    snapshotRead.await {
                        releaseSnapshot.await()
                        snapshotFinished.complete(Unit)
                        "snapshot"
                    }
                }.exceptionOrNull()
            assertTrue("expected the snapshot timeout", thrown is ConversationInitialLoadTimeoutException)
            releaseSnapshot.complete(Unit)
            snapshotFinished.await()
            snapshotRead.cancel()
        }

    @Test
    fun repeatedTimeoutsAndRetriesKeepSnapshotReadSingleFlight() =
        runTest {
            val releaseSnapshot = CompletableDeferred<Unit>()
            var activeReads = 0
            var maxActiveReads = 0
            var startedReads = 0
            val snapshotRead =
                SingleFlightBoundedInitialSnapshotRead<String>(10L, StandardTestDispatcher(testScheduler))
            try {
                repeat(3) { attempt ->
                    try {
                        snapshotRead.await {
                            startedReads += 1
                            activeReads += 1
                            maxActiveReads = maxOf(maxActiveReads, activeReads)
                            try {
                                releaseSnapshot.await()
                                "snapshot"
                            } finally {
                                activeReads -= 1
                            }
                        }
                        fail("expected the bounded snapshot read to remain unavailable")
                    } catch (throwable: ConversationInitialLoadException) {
                        val expected =
                            if (attempt == 0) {
                                throwable is ConversationInitialLoadTimeoutException
                            } else {
                                throwable is ConversationInitialLoadStillInFlightException
                            }
                        assertTrue(expected)
                    }
                }
                assertEquals(1, startedReads)
                assertEquals(1, maxActiveReads)
                assertEquals(1, activeReads)
                releaseSnapshot.complete(Unit)
                testScheduler.runCurrent()
                assertEquals(
                    "snapshot",
                    snapshotRead.await { error("a retry must consume the retained producer result") },
                )
                assertEquals(0, activeReads)
                assertEquals(1, startedReads)
            } finally {
                releaseSnapshot.complete(Unit)
                snapshotRead.cancel()
            }
        }

    @Test
    fun repeatedResourceRetriesReuseOneProducerAndTransferItsResult() =
        runTest {
            val releaseRead = CompletableDeferred<Unit>()
            var startedReads = 0
            var closeCount = 0
            val resourceRead =
                SingleFlightBoundedInitialResourceRead<String>(10L, StandardTestDispatcher(testScheduler)) {
                    closeCount += 1
                }
            try {
                val first =
                    runCatching {
                        resourceRead.await {
                            startedReads += 1
                            releaseRead.await()
                            "subscription"
                        }
                    }.exceptionOrNull()
                assertTrue(
                    "expected the first resource read to time out",
                    first is ConversationInitialLoadTimeoutException,
                )
                val second =
                    runCatching {
                        resourceRead.await { error("an active producer must remain single-flight") }
                    }.exceptionOrNull()
                assertTrue(
                    "expected the active resource read to reject a duplicate retry",
                    second is ConversationInitialLoadStillInFlightException,
                )
                assertEquals(1, startedReads)
                releaseRead.complete(Unit)
                testScheduler.runCurrent()
                assertEquals("subscription", resourceRead.await { error("a retry must consume the retained resource") })
                assertEquals(1, startedReads)
                assertEquals(0, closeCount)
            } finally {
                releaseRead.complete(Unit)
                resourceRead.cancel()
            }
        }

    @Test
    fun clearingResourceOwnerClosesALateResultExactlyOnce() =
        runTest {
            val releaseRead = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            var closeCount = 0
            val resourceRead =
                SingleFlightBoundedInitialResourceRead<String>(10L, StandardTestDispatcher(testScheduler)) {
                    closeCount += 1
                    closed.complete(Unit)
                }
            val thrown =
                runCatching {
                    resourceRead.await {
                        releaseRead.await()
                        "subscription"
                    }
                }.exceptionOrNull()
            assertTrue("expected the resource read to time out", thrown is ConversationInitialLoadTimeoutException)
            resourceRead.cancel()
            releaseRead.complete(Unit)
            closed.await()
            assertEquals(1, closeCount)
        }

    @Test
    fun nativeOpenTimeoutsRequireRestartInsteadOfRetry() {
        assertTrue(isTerminalOpenFailure(ConversationInitialLoadTimeoutException()))
        assertTrue(isTerminalOpenFailure(ConversationInitialLoadStillInFlightException()))
        assertEquals(false, isTerminalOpenFailure(IllegalStateException("stream ended")))
        assertEquals(false, shouldOfferConversationLoadRetry(ConversationInitialLoadTimeoutException()))
        assertEquals(false, shouldOfferConversationLoadRetry(ConversationInitialLoadStillInFlightException()))
        assertEquals(true, shouldOfferConversationLoadRetry(IllegalStateException("stream ended")))
    }

    private suspend fun <T> TestScope.boundedRead(
        budgetMillis: Long,
        read: suspend () -> T,
        closeLate: (T) -> Unit = {},
        onTimeout: () -> Nothing = { error("unexpected timeout") },
    ): T =
        awaitBoundedInitialResourceRead(
            budgetMillis = budgetMillis,
            producerDispatcher = StandardTestDispatcher(testScheduler),
            read = read,
            closeLate = closeLate,
            onTimeout = onTimeout,
        )
}
