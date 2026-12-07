package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
    fun stalledMarmotIoCallsCannotStarvePlainIoOrExceedTheLane() =
        assertLaneIsolated(MarmotDispatchers.marmotIo, MarmotDispatchers.MARMOT_IO_PARALLELISM)

    @Test
    fun stalledNotificationCallsCannotStarvePlainIoOrExceedTheLane() =
        assertLaneIsolated(MarmotDispatchers.notification, MarmotDispatchers.NOTIFICATION_PARALLELISM)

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
        try {
            assertEquals(true, allRunning.await(5, TimeUnit.SECONDS))
            assertNull(withTimeoutOrNull(300) { withContext(lane) { 1 } })
            assertEquals("the lane never runs more than its slots", slots, running.get())
            val plain = withTimeout(5_000) { withContext(Dispatchers.IO) { "plain" } }
            assertNotNull(plain)
        } finally {
            stall.countDown()
            withTimeout(5_000) { stalled.forEach { it.await() } }
        }
    }
}
