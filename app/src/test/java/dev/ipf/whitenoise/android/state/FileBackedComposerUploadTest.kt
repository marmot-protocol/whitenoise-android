package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.ui.conversation.media.StagedDocumentRead
import dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class FileBackedComposerUploadTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun cancellationDuringStagingStillReleasesTheStagedBatch() =
        runTest {
            val directory = temporary.newFolder("upload_sources")
            val read = readStagedDocument(directory, 8) { ByteArrayInputStream(ByteArray(8)) }
            val pinned = (read as StagedDocumentRead.Success).source
            val attachments =
                listOf(
                    PendingAttachment(byteArrayOf(1, 2, 3), "image/jpeg", "cover.jpg"),
                    PendingAttachment(ByteArray(0), "video/mp4", "clip.mp4", sourceFile = pinned),
                )
            var uploaded = false
            val call =
                launch {
                    coroutineContext.job.cancel()
                    withFileUploadRequest(attachments, caption = null, directory, maxCiphertextBytes = 1_000_000) {
                        uploaded = true
                    }
                }
            call.join()
            assertFalse(uploaded)
            assertEquals("only the send's own snapshot is left", listOf(pinned.file.name), directory.list()!!.toList())
            pinned.close()
            assertFalse("its pin was released, so closing it deletes the file", pinned.file.exists())
        }

    @Test
    fun controlIsRegisteredForTheCallAndWithdrawnBeforeRelease() =
        runTest {
            val control = RecordingControl()
            val result =
                withNativeTransferControl(
                    register = { cancel -> control.events += if (cancel == null) "withdraw" else "register" },
                    newControl = { control },
                ) { used ->
                    assertSame(control, used)
                    control.events += "upload"
                    7
                }
            assertEquals(7, result)
            assertEquals(listOf("register", "upload", "withdraw", "close"), control.events)
        }

    @Test
    fun cancellingTheCallerCancelsTheNativeControl() =
        runTest {
            val control = RecordingControl()
            val started = CompletableDeferred<Unit>()
            val call =
                launch {
                    withNativeTransferControl(register = {}, newControl = { control }) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            call.cancelAndJoin()
            assertEquals(listOf("cancel", "close"), control.events)
        }

    @Test
    fun aCancelRecordedBeforeTheTransferStopsItAsItRegisters() =
        runTest {
            val retained =
                RetainedMediaUpload(attachments = emptyList(), caption = null).apply { requestTransferCancel() }
            val control = RecordingControl()
            withNativeTransferControl(retained::attachTransferCancel, newControl = { control }) {
                assertEquals("cancelled before any work", listOf("cancel"), control.events)
            }
            assertEquals(listOf("cancel", "close"), control.events)
        }

    @Test
    fun progressIsReadWhileTheCallRunsAndOnceMoreAtTheEnd() =
        runBlocking {
            val control = RecordingControl()
            val heard = mutableListOf<Long>()
            val runningCounterReported = CompletableDeferred<Unit>()
            withNativeTransferControl(
                register = {},
                onProgress = { bytes ->
                    heard += bytes
                    if (bytes == 10L) runningCounterReported.complete(Unit)
                },
                newControl = { control },
            ) {
                control.counter = 10L
                withTimeout(10_000L) { runningCounterReported.await() }
                control.counter = 30L
            }
            assertTrue("the running counter was reported", 10L in heard)
            assertEquals("the final value is reported last", 30L, heard.last())
            assertEquals(listOf("close"), control.events)
        }

    @Test
    fun aFailedCallReportsItsLastCounterBeforeRelease() =
        runBlocking {
            val control = RecordingControl()
            val heard = mutableListOf<Long>()
            val failure =
                runCatching {
                    withNativeTransferControl(register = {}, onProgress = { heard += it }, newControl = { control }) {
                        control.counter = 7L
                        error("upload refused")
                    }
                }.exceptionOrNull()
            assertEquals("upload refused", failure?.message)
            assertEquals(7L, heard.last())
            assertEquals(listOf("close"), control.events)
        }

    @Test
    fun anUnreadableCounterNeverFailsTheUpload() =
        runBlocking {
            val control = RecordingControl().apply { readable = false }
            val heard = mutableListOf<Long>()
            val result =
                withNativeTransferControl(register = {}, onProgress = { heard += it }, newControl = { control }) {
                    "sent"
                }
            assertEquals("sent", result)
            assertTrue(heard.isEmpty())
            assertEquals("one failed read, never retried", 1, control.failedReads)
            assertEquals(listOf("close"), control.events)
        }

    @Test
    fun withoutAListenerTheCounterIsNeverRead() =
        runTest {
            val control = RecordingControl()
            withNativeTransferControl(register = {}, newControl = { control }) { control.counter = 5L }
            assertTrue(control.reads.isEmpty())
        }
}

private class RecordingControl : MediaFileTransferControlFfi(NoPointer) {
    val events = mutableListOf<String>()
    val reads = mutableListOf<Long>()

    @Volatile var counter = 0L

    @Volatile private var closed = false

    @Volatile var readable = true

    @Volatile var failedReads = 0

    override fun processedBytes(): ULong {
        check(!closed) { "counter read after the control was released" }
        if (!readable) {
            failedReads += 1
            error("counter unavailable")
        }
        reads += counter
        return counter.toULong()
    }

    override fun cancel() {
        events += "cancel"
    }

    override fun close() {
        closed = true
        events += "close"
    }
}
