package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class NativeAttachmentObservationTest {
    @Test(timeout = 10_000)
    fun wakeDoesNotReenterCallback() =
        runBlocking {
            val scheduler = Any()
            val wake = CompletableDeferred<CancellableContinuation<Unit>>()
            val frames =
                queuedStateTransferFeed(AttachmentTransferStateFfi.NOT_REQUESTED, AttachmentTransferStateFfi.READY)
            val feed =
                object : NativeTransferFeed {
                    private var reads = 0

                    override suspend fun next(): AttachmentTransferSnapshotFfi? {
                        if (reads++ > 0) {
                            suspendCancellableCoroutine<Unit> { wake.complete(it) }
                            assertFalse("poll re-entered the callback's lock", Thread.holdsLock(scheduler))
                        }
                        return frames.next()
                    }

                    override fun close() = frames.close()
                }
            // Unconfined exposes the same inline callback resumption as Main.immediate.
            val observation = async(Dispatchers.Unconfined) { awaitNativeAttachment(open = { feed }) { null } }
            val continuation = wake.await()
            val nativeThread = Executors.newSingleThreadExecutor()
            try {
                nativeThread.submit { synchronized(scheduler) { continuation.resume(Unit) } }.get(5, TimeUnit.SECONDS)
                observation.await()
                assertEquals(1, frames.closes)
            } finally {
                nativeThread.shutdownNow()
            }
        }

    @Test
    fun demandFailureClosesObservation() =
        runTest {
            val feed = queuedStateTransferFeed(AttachmentTransferStateFfi.NOT_REQUESTED)
            val failure = runCatching { awaitNativeAttachment(feed) { error("admission failed") } }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(1, feed.closes)
        }

    @Test
    fun cancelledWaitClosesObservation() =
        runTest {
            val feed = queuedStateTransferFeed(AttachmentTransferStateFfi.NOT_REQUESTED)
            val failure =
                runCatching {
                    awaitNativeAttachment(feed) { throw CancellationException("observer left") }
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(1, feed.closes)
        }

    @Test
    fun initialSnapshotIsNotTheNewDemandOutcome() =
        runTest {
            val feed = queuedStateTransferFeed(AttachmentTransferStateFfi.CANCELLED, AttachmentTransferStateFfi.READY)
            awaitNativeAttachment(feed) { null }
            assertEquals(1, feed.closes)
        }

    @Test
    fun terminalDemandDoesNotWaitOrRetry() =
        runTest {
            for (terminal in listOf(
                AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
                AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
                AttachmentTransferStateFfi.RETRY_EXHAUSTED,
            )) {
                val feed = queuedStateTransferFeed(AttachmentTransferStateFfi.NOT_REQUESTED)
                val failure = runCatching { awaitNativeAttachment(feed) { terminal } }.exceptionOrNull()
                assertTrue(failure is NativeAttachmentTerminalException)
                assertEquals(1, feed.closes)
            }
        }
}
