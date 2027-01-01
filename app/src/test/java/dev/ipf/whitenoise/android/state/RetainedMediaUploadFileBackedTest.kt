package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaFileTransferProgressFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.ui.conversation.media.StagedDocumentRead
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class RetainedMediaUploadFileBackedTest {
    @get:Rule
    val temporary = TemporaryFolder()

    /** Only an in-memory attachment exposes bytes; a file-backed or empty one reads as absent, never as content. */
    @Test
    fun inMemoryBytesAreAbsentForFileBackedAndEmptyAttachments() {
        val bytes = byteArrayOf(1, 2, 3)
        val source = stagedSource(bytes)
        try {
            assertArrayEquals(bytes, PendingAttachment(bytes, "text/plain", "a.txt").inMemoryBytes)
            assertNull(PendingAttachment(ByteArray(0), "text/plain", "a.txt").inMemoryBytes)
            val fileBacked = PendingAttachment(ByteArray(0), "text/plain", "a.txt", sourceFile = source)
            assertNull(fileBacked.inMemoryBytes)
            assertEquals(3L, fileBacked.byteCount)
            assertTrue(fileBacked.hasContent)
        } finally {
            source.close()
        }
    }

    /** Ending a retained upload releases its lease once and hands every staged snapshot to the closer. */
    @Test
    fun releaseHandsStagedSnapshotsToTheCloserAfterTheIntakeRelease() {
        val first = stagedSource(byteArrayOf(1))
        val second = stagedSource(byteArrayOf(2))
        val upload =
            RetainedMediaUpload(
                attachments =
                    listOf(
                        PendingAttachment(ByteArray(0), "video/mp4", "a.mp4", sourceFile = first),
                        PendingAttachment(byteArrayOf(9), "image/jpeg", "b.jpg"),
                        PendingAttachment(ByteArray(0), "application/pdf", "c.pdf", sourceFile = second),
                    ),
                caption = null,
            )
        val events = mutableListOf<String>()
        upload.retainSource { events += "lease" }
        upload.releaseSource { source ->
            events += "close"
            source.close()
        }
        upload.releaseSource { events += "second close" }
        assertEquals(listOf("lease", "close", "close", "second close", "second close"), events)
        assertFalse(first.file.exists())
        assertFalse(second.file.exists())
    }

    /** A Cancel pressed before the transfer registers is kept and stops it at registration; reported once. */
    @Test
    fun transferCancelIsKeptUntilTheTransferRegistersAndReportedOnce() {
        val upload = RetainedMediaUpload(attachments = emptyList(), caption = null)
        var cancels = 0
        upload.requestTransferCancel()
        assertEquals("nothing is running yet", 0, cancels)
        upload.attachTransferCancel { cancels += 1 }
        assertEquals("the waiting send is stopped as its transfer registers", 1, cancels)
        upload.requestTransferCancel()
        assertEquals("a second press reaches the running transfer", 2, cancels)
        upload.attachTransferCancel(null)
        upload.requestTransferCancel()
        assertEquals("a returned transfer is not called again", 2, cancels)
        assertTrue(upload.consumeTransferCancelRequest())
        assertFalse(upload.consumeTransferCancelRequest())
        upload.attachTransferCancel { cancels += 1 }
        assertEquals("a consumed request does not stop a later transfer", 2, cancels)
    }

    /** A server refused the whole body, so the new attempt starts at zero despite the high-water mark. */
    @Test
    fun aSecondServerResetsTheFileProgress() =
        runBlocking {
            val source = stagedSource(ByteArray(100))
            try {
                val file = PendingAttachment(ByteArray(0), "application/pdf", "big.pdf", sourceFile = source)
                val upload = RetainedMediaUpload(attachments = listOf(file), caption = null)
                val retry = MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 0uL, 116uL, 2u)
                val control =
                    object : MediaFileTransferControlFfi(NoPointer) {
                        override fun processedBytes(): ULong = 348uL

                        override fun progress() = retry
                    }
                withNativeTransferControl(
                    upload::attachTransferCancel,
                    upload::reportTransferProgress,
                    { control },
                ) { Unit }
                assertEquals(FileUploadPhase.UPLOADING, upload.uploadProgress.value?.phase)
                assertEquals(0L, upload.uploadProgress.value?.phaseBytes)
            } finally {
                source.close()
            }
        }

    /** A retry or a new encryption pass replaces a completed attempt, even if polling skipped the pause. */
    @Test
    fun aSingleStagedFileReportsProgressUntilItsAttemptIsCleared() {
        val source = stagedSource(ByteArray(100))
        try {
            val upload =
                RetainedMediaUpload(
                    attachments =
                        listOf(PendingAttachment(ByteArray(0), "application/pdf", "big.pdf", sourceFile = source)),
                    caption = null,
                )
            assertNull(upload.uploadProgress.value)

            fun report(
                phase: FileUploadPhase,
                count: ULong,
                total: ULong,
                attempt: UInt,
            ) {
                upload.reportTransferProgress(MediaFileTransferProgressFfi(phase, count, total, attempt))
                val expected = FileUploadProgress(phase, count.toLong(), total.toLong(), attempt)
                assertEquals(expected, upload.uploadProgress.value)
            }

            report(FileUploadPhase.UPLOADING, 116uL, 116uL, 1u)
            report(FileUploadPhase.RETRYING, 0uL, 0uL, 1u)
            report(FileUploadPhase.UPLOADING, 0uL, 116uL, 2u)
            report(FileUploadPhase.UPLOADING, 116uL, 116uL, 2u)
            report(FileUploadPhase.UPLOADING, 0uL, 116uL, 3u)
            report(FileUploadPhase.ENCRYPTING, 1uL, 100uL, 0u)
            report(FileUploadPhase.MIRRORING, 10uL, 116uL, 1u)
            report(FileUploadPhase.FINISHING, 0uL, 0uL, 0u)
            upload.clearTransferProgress()
            assertNull(upload.uploadProgress.value)
            report(FileUploadPhase.UPLOADING, 35uL, 116uL, 1u)
            upload.requestTransferCancel()
            assertNull(upload.uploadProgress.value)
            upload.reportTransferProgress(MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 40uL, 116uL, 1u))
            assertNull(upload.uploadProgress.value)
        } finally {
            source.close()
        }
    }

    /** MDK's counter is per item, so an album, or a send held in memory, never shows byte progress. */
    @Test
    fun albumsAndInMemorySendsShowNoProgress() {
        val source = stagedSource(ByteArray(100))
        try {
            val album =
                RetainedMediaUpload(
                    attachments =
                        listOf(
                            PendingAttachment(ByteArray(0), "video/mp4", "a.mp4", sourceFile = source),
                            PendingAttachment(byteArrayOf(9), "image/jpeg", "b.jpg"),
                        ),
                    caption = null,
                )
            val inMemory =
                RetainedMediaUpload(listOf(PendingAttachment(byteArrayOf(1, 2), "text/plain", "a.txt")), null)
            val snapshot = MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 1uL, 100uL, 1u)
            album.reportTransferProgress(snapshot)
            inMemory.reportTransferProgress(snapshot)
            assertNull(album.uploadProgress.value)
            assertNull(inMemory.uploadProgress.value)
        } finally {
            source.close()
        }
    }

    /** Stages [bytes] into a private snapshot under the test directory. */
    private fun stagedSource(bytes: ByteArray): StagedUploadSource {
        val read = readStagedDocument(temporary.root, bytes.size.toLong()) { ByteArrayInputStream(bytes) }
        return (read as StagedDocumentRead.Success).source
    }
}
