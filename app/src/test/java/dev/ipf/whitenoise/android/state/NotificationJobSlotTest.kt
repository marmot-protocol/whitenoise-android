package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationJobSlotTest {
    @Test
    fun reconnectWakeDuringFailedSubscribeSkipsThePendingBackoff() =
        runTest {
            val retryWake = MutableStateFlow(0L)
            val capturedBeforeSubscribe = retryWake.value

            // Models reconnect arriving while subscribe/cleanup is still in flight.
            retryWake.value += 1L
            awaitNotificationRetryWindow(
                retryWake = retryWake,
                capturedGeneration = capturedBeforeSubscribe,
                backoffMillis = 60_000L,
            )

            assertEquals(0L, currentTime)
        }

    @Test
    fun listenerUsesTheNormalBackoffWithoutAReconnectWake() =
        runTest {
            val retryWake = MutableStateFlow(0L)

            awaitNotificationRetryWindow(
                retryWake = retryWake,
                capturedGeneration = retryWake.value,
                backoffMillis = 1_000L,
            )

            assertEquals(1_000L, currentTime)
        }

    @Test
    fun listenerBackoffRemainsCancellable() =
        runTest {
            val retryWake = MutableStateFlow(0L)
            val waiting =
                async(start = CoroutineStart.UNDISPATCHED) {
                    awaitNotificationRetryWindow(
                        retryWake = retryWake,
                        capturedGeneration = retryWake.value,
                        backoffMillis = 60_000L,
                    )
                }

            runCurrent()
            assertFalse(waiting.isCompleted)
            waiting.cancel()
            assertTrue(waiting.isCancelled)
        }

    @Test
    fun activeReceiverIsReusedWithoutWaiting() =
        runTest {
            var waited = false

            val ready =
                awaitActiveNotificationReceiver(
                    isReceiverActive = { true },
                    listenerJob = Job(),
                    awaitReceiverActive = { waited = true },
                )

            assertTrue(ready)
            assertFalse(waited)
        }

    @Test
    fun reconnectAwaitsTheReceiverOwnedByTheCurrentListenerJob() =
        runTest {
            var receiverActive = false
            val receiverAttached = CompletableDeferred<Unit>()
            val listenerJob = Job()

            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    awaitActiveNotificationReceiver(
                        isReceiverActive = { receiverActive },
                        listenerJob = listenerJob,
                        awaitReceiverActive = { receiverAttached.await() },
                    )
                }

            assertFalse("the receiver was not active yet", result.isCompleted)
            receiverActive = true
            receiverAttached.complete(Unit)

            assertTrue(result.await())
            listenerJob.cancel()
        }

    @Test
    fun reconnectStopsWaitingWhenTheOwningListenerEnds() =
        runTest {
            val listenerJob = Job()

            val result =
                async {
                    awaitActiveNotificationReceiver(
                        isReceiverActive = { false },
                        listenerJob = listenerJob,
                        awaitReceiverActive = { awaitCancellation() },
                    )
                }

            listenerJob.complete()

            assertFalse(result.await())
        }

    @Test
    fun startIfInactiveStartsOnlyOneJobAcrossConcurrentCallers() {
        val slot = NotificationJobSlot()
        val started = AtomicInteger(0)
        val go = CountDownLatch(1)
        val workers =
            List(32) {
                thread {
                    go.await()
                    slot.startIfInactive {
                        started.incrementAndGet()
                        Job()
                    }
                }
            }
        go.countDown()
        workers.forEach { it.join() }

        assertEquals(1, started.get())
    }

    /**
     * The slot stays reserved while its cancelled job is still stopping. The teardown gate is released
     * in `finally`, so a failed reservation assertion ends the test instead of parking it (#3727).
     */
    @Test
    fun cancellationReservesTheSlotUntilTheOwnedJobHasStopped() =
        runTest {
            val slot = NotificationJobSlot()
            var cancellationEntered = false
            val releaseCancellation = CompletableDeferred<Unit>()
            val listener =
                launch {
                    try {
                        awaitCancellation()
                    } finally {
                        cancellationEntered = true
                        withContext(NonCancellable) {
                            releaseCancellation.await()
                        }
                    }
                }
            slot.startIfInactive { listener }
            runCurrent()

            val cancellation = launch { slot.cancelAndJoin() }
            var replacementStarts = 0
            try {
                runCurrent()
                assertTrue(cancellationEntered)

                val duringCancellation =
                    slot.currentOrStart {
                        replacementStarts += 1
                        Job()
                    }
                assertNull("a concurrent startup must not escape account teardown", duringCancellation)
                assertEquals(0, replacementStarts)
            } finally {
                // Release the NonCancellable teardown even when an assertion failed, so the scope can finish.
                releaseCancellation.complete(Unit)
                cancellation.join()
            }

            val afterCancellation =
                slot.currentOrStart {
                    replacementStarts += 1
                    Job()
                }
            assertNotNull(afterCancellation)
            assertEquals(1, replacementStarts)
            slot.cancelAndJoin()
        }
}
