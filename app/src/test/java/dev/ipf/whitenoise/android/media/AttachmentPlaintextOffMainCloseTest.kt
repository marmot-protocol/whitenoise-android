package dev.ipf.whitenoise.android.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executors

/**
 * Pins where a retained lease is released: its file is deleted on a worker even when the caller runs on a single
 * UI-like thread, on success, failure and cancellation alike.
 */
class AttachmentPlaintextOffMainCloseTest {
    @Volatile private var callerThread: Thread? = null
    private val callerExecutor =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, CALLER_THREAD).also { callerThread = it } }
    private val caller = callerExecutor.asCoroutineDispatcher()

    /** Stops the caller thread. */
    @After
    fun tearDown() {
        caller.close()
    }

    /** A completed read hands the bytes back and deletes the lease file off the caller's thread. */
    @Test
    fun aCompletedReadDeletesTheLeaseOffTheCallerThread() =
        runBlocking {
            val file = DeleteRecordingFile.with(BYTES)

            val bytes =
                withContext(caller) {
                    AttachmentPlaintext.Lease(DiskByteCacheLease(file)).useClosingOffMain { it.readWithin(LIMIT) }
                }

            assertArrayEquals(BYTES, bytes)
            assertDeletedOffCaller(file)
        }

    /** A rejected read still releases the lease off the caller's thread and reports the rejection. */
    @Test
    fun aFailedReadDeletesTheLeaseOffTheCallerThread() =
        runBlocking {
            val file = DeleteRecordingFile.with(BYTES)

            val failure =
                runCatching {
                    withContext(caller) {
                        AttachmentPlaintext.Lease(DiskByteCacheLease(file)).useClosingOffMain {
                            it.readWithin(BYTES.size - 1L)
                        }
                    }
                }.exceptionOrNull()

            assertTrue("expected the over-budget rejection: $failure", failure is AttachmentTooLargeToPresentException)
            assertDeletedOffCaller(file)
        }

    /** A cancelled reader still releases the lease, and still off the caller's thread. */
    @Test
    fun aCancelledReadDeletesTheLeaseOffTheCallerThread() =
        runBlocking {
            val file = DeleteRecordingFile.with(BYTES)
            val entered = CompletableDeferred<Unit>()
            val read =
                async(caller) {
                    AttachmentPlaintext.Lease(DiskByteCacheLease(file)).useClosingOffMain {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            entered.await()

            read.cancel()
            val outcome = runCatching { read.await() }.exceptionOrNull()

            assertTrue("expected cancellation, got $outcome", outcome is CancellationException)
            assertDeletedOffCaller(file)
        }

    /** Memory-backed plaintext owns no file, so it closes in place without a dispatch. */
    @Test
    fun memoryBackedPlaintextClosesOnTheCallerThread() =
        runBlocking {
            val plaintext = RecordingBytes()

            withContext(caller) { plaintext.useClosingOffMain { it.readWithin(LIMIT) } }

            // Compares threads, not names: coroutine debug mode renames a thread while a coroutine runs on it.
            assertSame(callerThread, plaintext.closedOn)
        }

    private fun assertDeletedOffCaller(file: DeleteRecordingFile) {
        val thread = file.deletedOn
        assertNotNull("the lease file was never deleted", thread)
        assertFalse("the lease file is still on disk", file.exists())
        assertNotSame("the lease was deleted on the caller's thread", callerThread, thread)
    }

    /** A lease file that remembers which thread deleted it. */
    private class DeleteRecordingFile(
        path: String,
    ) : File(path) {
        @Volatile var deletedOn: Thread? = null

        override fun delete(): Boolean {
            deletedOn = Thread.currentThread()
            return super.delete()
        }

        companion object {
            fun with(bytes: ByteArray): DeleteRecordingFile {
                val temp = File.createTempFile("retained", ".lease").apply { writeBytes(bytes) }
                return DeleteRecordingFile(temp.path)
            }
        }
    }

    /** Memory-backed plaintext that records the thread that closed it. */
    private class RecordingBytes : AttachmentPlaintext {
        @Volatile var closedOn: Thread? = null

        override val size: Long = BYTES.size.toLong()

        override fun copyTo(output: OutputStream) = output.write(BYTES)

        override fun close() {
            assertSame(null, closedOn)
            closedOn = Thread.currentThread()
        }
    }

    private companion object {
        const val CALLER_THREAD = "ui-like-caller"
        const val LIMIT = 1_024L
        val BYTES = byteArrayOf(1, 2, 3, 4)
    }
}
