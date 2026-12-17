package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MarmotDispatchersTest {
    @Test
    fun stalledMarmotIoCallsCannotStarvePlainIoOrExceedTheLane() {
        assertLaneIsolated(MarmotDispatchers.marmotIo, MarmotDispatchers.MARMOT_IO_PARALLELISM)
    }

    /** Proves a saturated `marmotTransfer` lane respects its cap and never starves plain `Dispatchers.IO`. */
    @Test
    fun stalledMarmotTransferCallsCannotStarvePlainIoOrExceedTheLane() {
        assertLaneIsolated(MarmotDispatchers.marmotTransfer, MarmotDispatchers.MARMOT_TRANSFER_PARALLELISM)
    }

    /** Proves saturating `marmotTransfer` never head-of-line blocks `marmotIo` and fails fast on regression. */
    @Test
    fun stalledMarmotTransferCallsCannotStarveMarmotIo() =
        runBlocking {
            val slots = MarmotDispatchers.MARMOT_TRANSFER_PARALLELISM
            val stall = CountDownLatch(1)
            val allRunning = CountDownLatch(slots)
            val stalled =
                List(slots * 2) {
                    async(MarmotDispatchers.marmotTransfer) {
                        allRunning.countDown()
                        stall.await()
                    }
                }
            val shortRead = CompletableDeferred<String>()
            val probe = launch(MarmotDispatchers.marmotIo) { shortRead.complete("timeline") }
            try {
                assertEquals(true, allRunning.await(5, TimeUnit.SECONDS))
                assertEquals("timeline", withTimeout(5_000) { shortRead.await() })
            } finally {
                stall.countDown()
                withTimeout(5_000) {
                    stalled.forEach { it.await() }
                    probe.join()
                }
            }
        }

    @Test
    fun stalledNotificationCallsCannotStarvePlainIoOrExceedTheLane() {
        assertLaneIsolated(MarmotDispatchers.notification, MarmotDispatchers.NOTIFICATION_PARALLELISM)
    }

    private fun assertLaneIsolated(
        lane: CoroutineDispatcher,
        slots: Int,
    ) = runBlocking {
        val stall = CountDownLatch(1)
        val running = AtomicInteger(0)
        val allRunning = CountDownLatch(slots)
        val stalled =
            List(slots * 2) {
                async(lane) {
                    running.incrementAndGet()
                    allRunning.countDown()
                    stall.await()
                }
            }
        // Launched apart from the timeout: cancelling a withContext queued on a full lane would wait for a slot.
        val probeRan = CompletableDeferred<Unit>()
        val probe = launch(lane) { probeRan.complete(Unit) }
        try {
            assertEquals(true, allRunning.await(5, TimeUnit.SECONDS))
            assertNull("a full lane runs nothing more", withTimeoutOrNull(300) { probeRan.await() })
            assertEquals("the lane never runs more than its slots", slots, running.get())
            val plain = withTimeout(5_000) { withContext(Dispatchers.IO) { "plain" } }
            assertNotNull(plain)
        } finally {
            stall.countDown()
            withTimeout(5_000) {
                stalled.forEach { it.await() }
                probe.join()
            }
        }
    }
}
