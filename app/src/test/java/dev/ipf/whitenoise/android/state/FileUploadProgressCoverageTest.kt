package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaFileTransferProgressFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner.stripCommentsAndStrings
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Verify the live reporting path with the watchdog's cumulative byte count already at its maximum. */
class FileUploadProgressCoverageTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Each transition must reach the real retained flow before the next sample is made available. */
    @Test
    fun composerPublishesEachAttemptEvenWhenItMissesThePause() {
        val poller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/FileBackedComposerUpload.kt")
        val body = stripCommentsAndStrings(poller.functionBody("reportTransferProgress"))
        assertFalse("the start watchdog alone uses the counter", "processedBytes" in body)
        val readings =
            listOf(
                MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 116uL, 116uL, 1u),
                MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 0uL, 116uL, 2u),
                MediaFileTransferProgressFfi(FileUploadPhase.RETRYING, 0uL, 0uL, 2u),
                MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 50uL, 116uL, 3u),
                MediaFileTransferProgressFfi(FileUploadPhase.ENCRYPTING, 1uL, 100uL, 0u),
                MediaFileTransferProgressFfi(FileUploadPhase.MIRRORING, 1uL, 116uL, 1u),
                MediaFileTransferProgressFfi(FileUploadPhase.FINISHING, 0uL, 0uL, 0u),
            )
        val current = AtomicReference(readings.first())
        val control =
            object : MediaFileTransferControlFfi(NoPointer) {
                override fun processedBytes(): ULong = 348uL

                override fun progress() = current.get()
            }
        val upload = stagedUpload()
        upload.newTransferControl = { control }
        runBlocking {
            withTimeout(10_000) {
                upload.boundedTransfer {
                    for (reading in readings) {
                        current.set(reading)
                        upload.uploadProgress.first { it == reading.toUploadProgress() }
                    }
                }
            }
        }
        assertEquals(readings.last().toUploadProgress(), upload.uploadProgress.value)
    }

    /** Race the first sample against a cancellation when clearing an already empty flow is a no-op. */
    @Test
    fun cancellingTheFirstReadingAlwaysLeavesAnEmptyFlow() {
        val upload = stagedUpload()
        val sample = MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 1uL, 116uL, 1u)
        val barrier = CyclicBarrier(2)
        val rounds = 5_000
        val reader =
            thread {
                repeat(rounds) {
                    barrier.await(10, TimeUnit.SECONDS)
                    upload.reportTransferProgress(sample)
                    barrier.await(10, TimeUnit.SECONDS)
                }
            }
        var stale = 0
        repeat(rounds) {
            barrier.await(10, TimeUnit.SECONDS)
            upload.requestTransferCancel()
            barrier.await(10, TimeUnit.SECONDS)
            if (upload.uploadProgress.value != null) stale++
            upload.consumeTransferCancelRequest()
        }
        reader.join()
        assertEquals(0, stale)
    }

    /** A single staged file shows progress, unlike an album or an in-memory send. */
    private fun stagedUpload(): RetainedMediaUpload {
        val file = temporary.newFile().apply { writeBytes(ByteArray(100)) }
        val source = StagedUploadSource(file, file.length())
        val attachment = PendingAttachment(ByteArray(0), "application/pdf", "big.pdf", sourceFile = source)
        return RetainedMediaUpload(listOf(attachment), caption = null)
    }
}
