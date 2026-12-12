package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

/** #2556: the watchdog bounds only the wait before a transfer starts; a started transfer is never cancelled. */
@OptIn(ExperimentalCoroutinesApi::class)
class ForwardUploadStallTest {
    private var cancels = 0
    private val nativeCancelled = CompletableDeferred<Unit>()

    @Test
    fun aTransferThatNeverStartsIsAbandonedAndReportedAsStalled() =
        runTest {
            val failure = runCatching { watch({ 0L }) { awaitCancellation() } }.exceptionOrNull()
            assertTrue("$failure", failure is ForwardUploadStalledException)
            assertEquals(1, cancels)
            assertEquals(FORWARD_UPLOAD_START_MILLIS, testScheduler.currentTime)
            assertTrue("the caller was never cancelled", coroutineContext.isActive)
        }

    @Test
    fun aQueuedBindingCallOnTheIoDispatcherIsAbandonedAtTheBound() =
        runTest {
            val ioCallStarted = CountDownLatch(1)
            val failure =
                runCatching {
                    watch({
                        ioCallStarted.await(IO_CALL_START_WAIT_SECONDS, TimeUnit.SECONDS)
                        0L
                    }) {
                        withContext(Dispatchers.IO) { suspendCancellableCoroutine<Unit> { ioCallStarted.countDown() } }
                    }
                }.exceptionOrNull()
            assertEquals("the I/O call never started", 0L, ioCallStarted.count)
            assertTrue("$failure", failure is ForwardUploadStalledException)
            assertEquals(1, cancels)
            assertEquals(FORWARD_UPLOAD_START_MILLIS, testScheduler.currentTime)
        }

    @Test
    fun aNativeErrorAfterTheCancelIsReportedAsStalled() =
        runTest {
            val failure =
                runCatching {
                    watch({ 0L }) {
                        nativeCancelled.await()
                        throw IllegalStateException("native transfer cancelled")
                    }
                }.exceptionOrNull()
            assertTrue("$failure", failure is ForwardUploadStalledException)
            assertEquals(1, cancels)
        }

    @Test
    fun aStartedTransferIsNeverCancelledWhileItsHighWaterMarkStandsStill() =
        runTest {
            var counter = 0L
            val result =
                watch({ counter }) {
                    delay(FORWARD_UPLOAD_START_MILLIS / 2)
                    counter = LARGE_ITEM_BYTES
                    delay(FORWARD_UPLOAD_START_MILLIS * 5)
                    "uploaded"
                }
            assertEquals("uploaded", result)
            assertEquals(0, cancels)
        }

    @Test
    fun aTransferAlreadyUnderWayAtTheFirstReadingIsNeverCancelled() =
        runTest {
            val result =
                watch({ LARGE_ITEM_BYTES }) {
                    delay(FORWARD_UPLOAD_START_MILLIS * 5)
                    "uploaded"
                }
            assertEquals("uploaded", result)
            assertEquals(0, cancels)
        }

    @Test
    fun aFinishedUploadStopsTheWatchdog() =
        runTest {
            assertEquals("uploaded", watch({ 0L }) { "uploaded" })
            advanceTimeBy(FORWARD_UPLOAD_START_MILLIS * 2)
            runCurrent()
            assertEquals(0, cancels)
        }

    @Test
    fun anUnreadableCounterNeverFailsTheUpload() =
        runTest {
            var reads = 0
            val result =
                watch({ if (reads++ == 0) 0L else throw IllegalStateException("counter closed") }) {
                    delay(FORWARD_UPLOAD_START_MILLIS * 3)
                    "uploaded"
                }
            assertEquals("uploaded", result)
            assertEquals(0, cancels)
        }

    @Test
    fun anOrdinaryFailureKeepsItsOwnError() =
        runTest {
            val own = IOException("server refused")
            val failure = runCatching { watch({ 0L }) { throw own } }.exceptionOrNull()
            assertEquals(own.javaClass, failure?.javaClass)
            assertEquals(own.message, failure?.message)
            assertEquals(0, cancels)
        }

    @Test
    fun theCallersCancellationStaysACancellation() =
        runTest {
            val upload = async(start = CoroutineStart.UNDISPATCHED) { watch({ 0L }) { awaitCancellation() } }
            advanceTimeBy(FORWARD_UPLOAD_START_MILLIS / 2)
            upload.cancel()
            runCurrent()
            assertTrue(upload.isCancelled)
            assertEquals(0, cancels)
        }

    @Test
    fun aFailingNativeCancelStillAbandonsTheUpload() =
        runTest {
            val failure =
                runCatching {
                    withUploadStartWatchdog(
                        startMillis = FORWARD_UPLOAD_START_MILLIS,
                        progress = { 0L },
                        cancel = { throw IllegalStateException("control closed") },
                        pollContext = EmptyCoroutineContext,
                    ) { awaitCancellation() }
                }.exceptionOrNull()
            assertTrue("$failure", failure is ForwardUploadStalledException)
        }

    private suspend fun <T> watch(
        progress: () -> Long,
        upload: suspend () -> T,
    ): T =
        withUploadStartWatchdog(
            startMillis = FORWARD_UPLOAD_START_MILLIS,
            progress = progress,
            cancel = {
                cancels += 1
                nativeCancelled.complete(Unit)
            },
            pollContext = EmptyCoroutineContext,
            upload = upload,
        )

    private companion object {
        const val LARGE_ITEM_BYTES = 6_000_000L
        const val IO_CALL_START_WAIT_SECONDS = 5L
    }
}
