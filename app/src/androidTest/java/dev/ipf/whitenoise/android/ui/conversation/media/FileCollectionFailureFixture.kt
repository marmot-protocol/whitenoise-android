package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.HeldAttachmentCancellationProbe
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.media.PhotoCollectionRecoveryFixture.RecoveryRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Sends files through the real conversation against the loopback media server while that server rejects chosen
 * uploads or the device loses its network (#6519), and checks what the generated receiver actually got.
 */
internal class FileCollectionFailureFixture(
    private val rule: ComposeContentTestRule,
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val recovery = PhotoCollectionRecoveryFixture(rule)

    /**
     * Twelve PDFs and one EPUB with the server rejecting files 2 and 7: the other eleven arrive with nobody acting,
     * the chat says so, and Retry failed sends exactly the two that failed.
     */
    fun verifyFailedFilesAreSetAsideAndRetriedTogether() =
        recovery.withRecoveryRun { run ->
            val files = generatedFiles(run.session.root, PDF_COUNT)
            val port = run.session.blobPort
            recovery.mountConversation(run)
            // The runner keeps one media server for every journey it runs, so only uploads from here on count.
            val completed: suspend () -> Int = {
                HeldAttachmentCancellationProbe.ledger(port).count { it.getString("kind") == COMPLETE }
            }
            val completedBefore = completed()
            HeldAttachmentCancellationProbe.control(port, "/__reject-files/2,7")
            val operation = send(run, files)
            rule.waitUntil(SEND_TIMEOUT_MS) { operation()?.phase == CollectionOperationPhase.BLOCKED }
            val ended = requireNotNull(operation())
            assertEquals(files.size, ended.total)
            assertEquals(files.size - 2, ended.published)
            assertEquals(listOf(1, 6), ended.failedChunks.map { it.index })
            val summary = context.getString(R.string.attachment_collection_sent_failed, files.size - 2, files.size, 2)
            rule.waitUntil(30_000) { rule.onNodeWithText(summary).isDisplayed() }
            rule.onNodeWithTag("conversation.attachment.collection.progress").assertDoesNotExist()
            assertReceived(run, files.map { it.name } - setOf(files[1].name, files[6].name))

            HeldAttachmentCancellationProbe.control(port, "/__allow-uploads")
            rule.onNodeWithText(context.getString(R.string.attachment_collection_retry_failed)).performClick()
            rule.waitUntil(SEND_TIMEOUT_MS) { operation() == null }
            rule.onNodeWithText(summary).assertDoesNotExist()
            assertReceived(run, files.map { it.name })
            assertEquals("no file is uploaded twice", files.size, completed() - completedBefore)
        }

    /**
     * The device loses its network under the first of four files: no file is marked failed, the rest wait, and the
     * send finishes on its own once the network is back.
     */
    fun verifyRemainingFilesWaitForTheConnection() =
        recovery.withRecoveryRun { run ->
            val state = run.harness.state
            val controller = run.harness.controller
            val files = generatedFiles(run.session.root, WAITING_PDF_COUNT)
            val port = run.session.blobPort
            // The injected fixture state never ran the app's bootstrap. A returning network would run it now, on the
            // device's own empty root, and replace the fixture's runtime, so the state counts as started and the
            // notification recovery after a reconnect stays off.
            state.bootstrapCompleted = true
            state.networkNotificationRecoverySuppressed = true
            // The injected fixture state skips process callbacks, so the unchanged real listener is registered here.
            withContext(Dispatchers.IO) { state.network.registerActiveNetworkListener() }
            rule.waitUntil(30_000) { state.connectivitySignals.value.let { it.networkObserved && !it.routeLost } }
            recovery.mountConversation(run)
            HeldAttachmentCancellationProbe.control(port, "/__hold-uploads")
            val operation = send(run, files)
            rule.waitUntil(60_000) { operation()?.nextChunk?.clientToken != null }
            try {
                setNetwork(enabled = false)
                rule.waitUntil(60_000) { state.connectivitySignals.value.routeLost }
                HeldAttachmentCancellationProbe.control(port, "/__fail-uploads-after/0")
                rule.waitUntil(SEND_TIMEOUT_MS) {
                    val first = operation()?.chunks?.first()
                    val queued = first?.clientToken?.let { controller.optimisticMessages["msg:$it"] }
                    first?.state == CollectionChunkState.PLANNED && queued?.status == MessageStatus.Failed
                }
                HeldAttachmentCancellationProbe.control(port, "/__allow-uploads")
                delay(QUIET_MS)
                val waiting = requireNotNull(operation())
                assertEquals(CollectionOperationPhase.RUNNING, waiting.phase)
                assertTrue("a lost connection fails no file", waiting.failedChunks.isEmpty())
                assertEquals(0, waiting.published)
                val behind = waiting.chunks.drop(1)
                assertTrue(behind.all { it.state == CollectionChunkState.PLANNED && it.clientToken == null })
                rule.onNodeWithTag("conversation.attachment.collection.details").performClick()
                val waitingLine = context.getString(R.string.attachment_collection_waiting_connection)
                rule.onNodeWithText(waitingLine).assertIsDisplayed()
            } finally {
                setNetwork(enabled = true)
            }
            recovery.awaitSend("the send to finish", SEND_TIMEOUT_MS, controller, operation) { it == null }
            assertReceived(run, files.map { it.name })
        }

    /** Sends [files] with a caption through the composer's staged-send entry point and returns the operation reader. */
    private fun send(
        run: RecoveryRun,
        files: List<File>,
    ): () -> AttachmentCollectionOperation? {
        val state = run.harness.state
        rule.runOnIdle {
            ConversationMediaSender(state, run.harness.controller, context, onRevealSent = {}).sendStagedAttachments(
                imageSlots = emptyList(),
                documentUris = files.map(Uri::fromFile),
                caption = CAPTION,
            )
        }
        return {
            state.attachmentCollections.operations.value.values
                .singleOrNull { it.groupIdHex == run.peers.group }
        }
    }

    /** Turns the emulator's Wi-Fi and mobile data off or on together, as airplane mode would. */
    private fun setNetwork(enabled: Boolean) {
        val word = if (enabled) "enable" else "disable"
        listOf("svc wifi $word", "svc data $word").forEach { command ->
            instrumentation.uiAutomation.executeShellCommand(command).close()
        }
    }

    /** [pdfs] real PDFs of different sizes and, for the full set, one EPUB, so the server can tell the files apart. */
    private fun generatedFiles(
        root: File,
        pdfs: Int,
    ): List<File> {
        val reports = List(pdfs) { index -> pdf(File(root, "report-%02d.pdf".format(index + 1)), lines = index + 1) }
        val files = if (pdfs == PDF_COUNT) reports + epub(File(root, "handbook.epub")) else reports
        assertEquals("every file needs its own size", files.size, files.map { it.length() }.toSet().size)
        return files
    }

    /** Writes a one-page PDF with [lines] lines of text. */
    private fun pdf(
        file: File,
        lines: Int,
    ): File {
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, 1).create())
            val paint = Paint().apply { textSize = TEXT_SIZE }
            repeat(lines) { line ->
                page.canvas.drawText("${file.name} line ${line + 1} of $lines", MARGIN, MARGIN * (line + 2), paint)
            }
            document.finishPage(page)
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        return file
    }

    /** Writes a minimal EPUB container: the stored mimetype entry first, then its container file. */
    private fun epub(file: File): File {
        val mimetype = "application/epub+zip".toByteArray()
        ZipOutputStream(file.outputStream()).use { zip ->
            val first =
                ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimetype.size.toLong()
                    compressedSize = mimetype.size.toLong()
                    crc = CRC32().apply { update(mimetype) }.value
                }
            zip.putNextEntry(first)
            zip.write(mimetype)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/container.xml"))
            zip.write("<container version=\"1.0\"><rootfiles/></container>".toByteArray())
            zip.closeEntry()
        }
        return file
    }

    /** Checks the receiver's native history holds exactly [names], each once, with the caption delivered once. */
    private suspend fun assertReceived(
        run: RecoveryRun,
        names: List<String>,
    ) = withContext(Dispatchers.IO) {
        withTimeout(RECEIPT_TIMEOUT_MS) {
            val query = TimelineMessageQueryFfi.page(run.peers.group, null, null, null, null, null, 60u)
            while (true) {
                val rows =
                    run.session.marmot
                        .timelineMessages(run.peers.receiver.label, query)
                        .messages
                val received = rows.flatMap { MessageAttachments.acceptedReferences(it.media) }.map { it.fileName }
                if (received.size >= names.size) {
                    assertEquals(names.sorted(), received.sorted())
                    assertEquals(1, rows.count { it.plaintext == CAPTION })
                    break
                }
                delay(200)
            }
        }
    }

    private companion object {
        const val CAPTION = "Disposable thirteen-file send"
        const val COMPLETE = "upload_complete"
        const val PDF_COUNT = 12
        const val WAITING_PDF_COUNT = 4
        const val PAGE_WIDTH = 595
        const val PAGE_HEIGHT = 842
        const val TEXT_SIZE = 12f
        const val MARGIN = 36f

        /** Each rejected file can run through MDK's own upload retries before the app sees it fail. */
        const val SEND_TIMEOUT_MS = 240_000L
        const val RECEIPT_TIMEOUT_MS = 60_000L

        /** Long enough for a send that wrongly went on without a connection to show up. */
        const val QUIET_MS = 5_000L
    }
}
