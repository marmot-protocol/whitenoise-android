package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A failed in-memory send that the retained-upload budget moved into a private file retries through MDK's file
 * upload with exactly the bytes it was sent with, and never through the in-memory upload again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class RetainedUploadSpillRetryTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun spilledFailedSendRetriesFromItsFileWithIdenticalBytes() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            var inMemoryUploads = 0
            val uploadedFromFiles = mutableListOf<ByteArray>()
            val controller =
                uploadCapturingController(
                    state,
                    inMemory = {
                        inMemoryUploads++
                        throw IllegalStateException("upload interrupted")
                    },
                    fromFiles = { request ->
                        request.attachments.forEach { uploadedFromFiles += File(it.sourcePath).readBytes() }
                        acceptedUploadResult(request.attachments.size)
                    },
                )
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(PendingAttachment(NOTES, "text/plain", "notes.txt")), caption = null)
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                assertEquals(1, inMemoryUploads)

                spillEverything(state, controller)

                val spilled = controller.pendingAttachmentsList(failed.record.messageIdHex).single()
                assertNull("the bytes left memory", spilled.inMemoryBytes)
                assertArrayEquals(NOTES, checkNotNull(spilled.sourceFile).file.readBytes())

                controller.retryFailedSend(failed)

                assertEquals("the retry never uploads from memory", 1, inMemoryUploads)
                assertEquals(1, uploadedFromFiles.size)
                assertArrayEquals("the retry uploads the bytes it started with", NOTES, uploadedFromFiles.single())
                assertTrue(
                    "the send settles",
                    controller.timeline.none { it.status == MessageStatus.Failed },
                )
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Runs the production budget over this controller's retained queue with a zero process cap and a spiller that
     * writes to the app's upload staging directory at once, so every settled in-memory send moves into a file.
     */
    private fun spillEverything(
        state: WhiteNoiseAppState,
        controller: ConversationController,
    ) {
        val directory = uploadSourcesDirectory(state.appContext.cacheDir)
        RetainedUploadBudget(
            RetainedUploadLimits(
                processMaxBytes = 0L,
                spiller = { attachments, done -> done(spillToStagedFiles(attachments, directory, ROOMY, ROOMY)) },
            ),
            closeStaged = { it.close() },
            owners = { listOf(RetainedUploadOwner("conversation", controller.retainedMediaUploads)) },
        ).enforce()
    }

    private companion object {
        const val ROOMY = 1L shl 40
        val NOTES = "Retry keeps every byte of this note.\n".toByteArray()
    }
}
