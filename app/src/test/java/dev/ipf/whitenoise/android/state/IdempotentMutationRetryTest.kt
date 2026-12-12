package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IdempotentMutationRetryTest {
    @Test
    fun retriesTypedRuntimeAndStorageContention() =
        runTest {
            listOf(
                MarmotKitException.AccountWorkerBusy(),
                MarmotKitException.RuntimeBusy(),
                MarmotKitException.AccountSessionBusy(),
                MarmotKitException.StorageBusy("database is locked"),
            ).forEach { transientFailure ->
                var attempts = 0
                val result =
                    retryIdempotentRuntimeMutation {
                        if (++attempts == 1) throw transientFailure
                        "accepted"
                    }
                assertEquals("accepted", result)
                assertEquals(2, attempts)
            }
        }

    @Test
    fun excludesAmbiguousAndTerminalBusyFailures() {
        listOf(
            MarmotKitException.AccountWorkerResponseTimedOut(),
            MarmotKitException.GroupSendQueueFull("group"),
            MarmotKitException.Publish("relay rejected event"),
            MarmotKitException.UnknownGroup("group"),
        ).forEach { assertFalse(isRetryableIdempotentMutationError(it)) }
    }

    @Test
    fun persistentContentionExhaustsTheBoundedBudget() =
        runTest {
            val attemptTimes = mutableListOf<Long>()
            val failure =
                failedRetry {
                    attemptTimes += testScheduler.currentTime
                    throw MarmotKitException.StorageBusy("database is locked")
                }
            assertTrue(failure is MarmotKitException.StorageBusy)
            assertEquals(listOf(0L, 700L, 2_100L, 4_900L, 9_900L, 14_900L, 19_900L, 24_900L, 29_900L), attemptTimes)
        }

    @Test
    fun retriesUntilMultiSecondCatchUpReleasesTheWorker() =
        runTest {
            var attempts = 0
            val result =
                retryIdempotentRuntimeMutation(timeSource = testScheduler.timeSource) {
                    attempts += 1
                    if (testScheduler.currentTime < 10_000L) throw MarmotKitException.AccountWorkerBusy()
                    "accepted"
                }
            assertEquals("accepted", result)
            assertEquals(6, attempts)
            assertEquals(14_900L, testScheduler.currentTime)
        }

    @Test
    fun slowNativeFailureCannotStartAnotherAttemptAfterTheDeadline() =
        runTest {
            var attempts = 0
            val expected = MarmotKitException.StorageBusy("database is locked")
            val failure =
                failedRetry {
                    attempts += 1
                    delay(30_000L)
                    throw expected
                }
            assertTrue(failure === expected)
            assertEquals(1, attempts)
        }

    @Test
    fun slowSuccessfulMutationIsNotTimedOutOrReplayed() =
        runTest {
            var attempts = 0
            val result =
                retryIdempotentRuntimeMutation(timeSource = testScheduler.timeSource) {
                    attempts += 1
                    delay(31_000L)
                    "accepted"
                }
            assertEquals("accepted", result)
            assertEquals(1, attempts)
        }

    @Test
    fun transportFailureStillStopsAfterThreeCalls() =
        runTest {
            val attemptTimes = mutableListOf<Long>()
            val failure =
                failedRetry {
                    attemptTimes += testScheduler.currentTime
                    throw MarmotKitException.TransportClosed()
                }
            assertTrue(failure is MarmotKitException.TransportClosed)
            assertEquals(listOf(0L, 700L, 1_400L), attemptTimes)
        }

    @Test
    fun transportFailureAfterContentionRetainsTheShortBudget() =
        runTest {
            var attempts = 0
            val expected = MarmotKitException.TransportClosed()
            val failure =
                failedRetry {
                    if (++attempts < 3) throw MarmotKitException.AccountWorkerBusy()
                    throw expected
                }
            assertTrue(failure === expected)
            assertEquals(3, attempts)
            assertEquals(2_100L, testScheduler.currentTime)
        }

    @Test
    fun expiredWindowAfterSuspensionDoesNotStartAnotherCall() =
        runTest {
            var attempts = 0
            val expected = MarmotKitException.AccountWorkerBusy()
            val failure =
                failedRetry(onTransientFailure = { delay(31_000L) }) {
                    attempts += 1
                    throw expected
                }
            assertTrue(failure === expected)
            assertEquals(1, attempts)
        }

    @Test
    fun ambiguousFailureDuringExtendedRetryIsNotReplayed() =
        runTest {
            var attempts = 0
            val expected = MarmotKitException.AccountWorkerResponseTimedOut()
            val failure =
                failedRetry {
                    if (++attempts < 5) throw MarmotKitException.AccountWorkerBusy()
                    throw expected
                }
            assertTrue(failure === expected)
            assertEquals(5, attempts)
        }

    @Test
    fun cancellationStopsRetryDuringBackoff() =
        runTest {
            var attempts = 0
            val retry =
                async {
                    retryIdempotentRuntimeMutation {
                        attempts += 1
                        throw MarmotKitException.AccountWorkerBusy()
                    }
                }
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(5, attempts)
            retry.cancelAndJoin()
            assertTrue(retry.isCancelled)
            assertEquals(5, attempts)
        }

    private suspend fun TestScope.failedRetry(
        onTransientFailure: suspend (Int) -> Unit = {},
        mutation: suspend () -> Unit,
    ): Throwable? =
        runCatching {
            retryIdempotentRuntimeMutation(onTransientFailure, testScheduler.timeSource, mutation)
        }.exceptionOrNull()
}
