package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ALBUM_VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SENDER_PICKS_AUTHORITY
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.composerSender
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.awaitLatch
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.draftContent
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.headerOnlyDeclaredDocPick
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.realAdmissionController
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.replyAppState
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.replyRecord
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.sparseDocPick
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedDescriptor
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedPick
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ImportedShareIdentity
import dev.ipf.whitenoise.android.ui.conversation.RestoredConversationAttachments
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import dev.ipf.whitenoise.android.ui.conversation.StagedMediaSendCompletion
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_ATTACHMENT_MAX_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_DISK_RESERVE_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.UploadStagingStorageFullException
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
import dev.ipf.whitenoise.android.ui.conversation.releaseExitingImportedShares
import dev.ipf.whitenoise.android.ui.conversation.settleStagedUpload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Edge-case regression tests for #5848: uncopied stored-file preservation across rollback + chat exit,
 * stored-file + inline disk reserve and pre-read raw-doc budget enforcement, and mid-copy cancellation
 * during direct-upload failure recovery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class FileBackedReplyEdgeCasesTest {
    @get:Rule val tempDir = TemporaryFolder()

    /** A failed non-consuming stored reply preserves its uncopied stored draft row across rollback + chat exit. */
    @Test
    fun uncopiedStoredReplyPreservesNativeDraftRowAcrossRollbackAndChatExitThenRetries() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "f2".repeat(32)
            val zipBytes = ByteArray(1024) { 2 }
            val rawPdf = pdfFixture("ghostscript")
            val zipId = "${DOCUMENT_ATTACHMENT_ID_PREFIX}zip-1"
            val pdfId = "${DOCUMENT_ATTACHMENT_ID_PREFIX}pdf-1"
            val zipDesc = storedDescriptor(zipId, "bundle.zip", "application/zip", zipBytes.size.toULong())
            val pdfDesc = storedDescriptor(pdfId, "doc.pdf", "application/pdf", rawPdf.size.toULong())
            val engine =
                FileBackedReplyEngine(
                    draftContent("mixed", null, zipDesc, pdfDesc),
                    mapOf(zipId to zipBytes, pdfId to rawPdf),
                )
            engine.failDraftChunkRead = true
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val sender = composerSender(state, controller)
            val zipPick = storedPick(zipId, "bundle.zip", "application/zip", zipBytes.size.toLong())
            val scrubbedPdfPick = scrubbedStoredPdfPick(pdfId, rawPdf)
            try {
                controller.retryMembers()
                val seeded =
                    requireNotNull(
                        controller.queueAttachments(listOf(zipPick, scrubbedPdfPick), "mixed", replyTarget = target),
                    )
                val retained = requireNotNull(controller.retainedMediaUploads.get(seeded.key))
                retained.newTransferControl = ::fakeFileTransferControl
                sender.settleStagedUpload(listOf(seeded), null, null, true, StagedMediaSendCompletion({}, {}, {}))
                joinMutations(state)

                assertTrue("uncopied stored reply must protect draft after rollback", retained.needsStoredDraftFiles)
                assertTrue(state.hasActiveRetainedReplyDraft(ACCOUNT_REF, GROUP_ID))
                val zipUri = Uri.fromFile(tempDir.newFile("exit.zip"))
                state.releaseExitingImportedShares(
                    PrivateShareFiles(state.appContext),
                    ACCOUNT_REF,
                    ImportedShareIdentity(ACCOUNT_REF, GROUP_ID, mapOf(zipUri.toString() to zipId)),
                    RestoredConversationAttachments(emptyList(), listOf(zipUri)),
                )
                joinMutations(state)
                assertEquals(listOf(zipId, pdfId), engine.currentDraft?.mediaAttachments?.map { it.id })

                engine.failDraftChunkRead = false
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)
                assertEquals(target, engine.admittedReplyTarget)
                assertFalse(state.hasActiveRetainedReplyDraft(ACCOUNT_REF, GROUP_ID))
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Scrubs [rawPdf] to a temporary staged file while retaining its original stored draft reference [pdfId]. */
    private fun scrubbedStoredPdfPick(
        pdfId: String,
        rawPdf: ByteArray,
    ): PendingAttachment {
        val scrubbedPdf = rawPdf.copyOf()
        assertTrue(PdfMetadataScrubber.scrub(scrubbedPdf) is PdfMetadataResult.Scrubbed)
        val scrubbedFile = tempDir.newFile("scrubbed.pdf").apply { writeBytes(scrubbedPdf) }
        return PendingAttachment(
            plaintextBytes = ByteArray(0),
            mediaType = "application/pdf",
            fileName = "doc.pdf",
            nativeDraftAttachmentId = pdfId,
            sourceFile = StagedUploadSource(scrubbedFile, scrubbedPdf.size.toLong()),
            nativeDraftFileBody = DraftStoredFile(pdfId, rawPdf.size.toLong()),
        )
    }

    /** Stored-file + inline and duplicate stored replies enforce the 64 MiB disk reserve upfront. */
    @Test
    fun storedFileAndInlineReplyEnforcesDiskReserveUpfront() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val engine = FileBackedReplyEngine(draft = null)
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state) { error("over-budget reply must not upload") }
            val zipUri = Uri.fromFile(tempDir.newFile("stored.zip"))
            val imgUri = Uri.fromFile(tempDir.newFile("photo.jpg"))
            val zipPick = storedPick("doc-zip", "bundle.zip", "application/zip", ALBUM_VIDEO_BYTES)
            val photoPick = PendingAttachment(ByteArray(1024 * 1024) { 1 }, "image/jpeg", "photo.jpg")
            val slot = PendingMediaSlot("slot-photo", imgUri)
            val wideBatch = FileBackedSendLimits(ALBUM_VIDEO_BYTES, ALBUM_VIDEO_BYTES * 3L)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord("f3".repeat(32))
                // Mixed stored ZIP + 1 MiB inline photo needs 1x private copy + 1x MDK copy + 2 MiB + 64 MiB reserve.
                val tightForZipAndPhoto = ALBUM_VIDEO_BYTES * 2L + FILE_BACKED_DISK_RESERVE_BYTES + 1024L
                assertSendRejected(
                    state,
                    controller,
                    listOf(slot),
                    listOf(zipUri),
                    mapOf(slot.id to photoPick),
                    mapOf(zipUri to zipPick),
                    wideBatch,
                    { tightForZipAndPhoto },
                    R.string.share_import_storage,
                )
                // Duplicate stored ZIP needs 1x private copy + 2x MDK copies + 64 MiB reserve.
                assertSendRejected(
                    state,
                    controller,
                    emptyList(),
                    listOf(zipUri, zipUri),
                    emptyMap(),
                    mapOf(zipUri to zipPick),
                    wideBatch,
                    { ALBUM_VIDEO_BYTES * 3L + FILE_BACKED_DISK_RESERVE_BYTES - 1024L },
                    R.string.share_import_storage,
                )
                // Direct standalone 400 MiB stored ZIP needs only 1x MDK copy + 64 MiB reserve (464 MiB <= 750 MiB).
                assertStandaloneStoredZipAdmitted(
                    state,
                    controller,
                    zipUri,
                    400L * 1024L * 1024L,
                    750L * 1024L * 1024L,
                )
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Prepares a standalone stored ZIP of [sizeBytes] under [freeBytes] free space and asserts admission succeeds. */
    private suspend fun assertStandaloneStoredZipAdmitted(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        uri: Uri,
        sizeBytes: Long,
        freeBytes: Long,
    ) {
        val zip = storedPick("doc-400m", "big.zip", "application/zip", sizeBytes)
        val limits = FileBackedSendLimits(FILE_BACKED_ATTACHMENT_MAX_BYTES, FILE_BACKED_ATTACHMENT_MAX_BYTES + 16L)
        val prepared =
            ConversationMediaSender(
                state,
                controller,
                state.appContext,
                fileBackedLimits = { limits },
                usableSpace = { freeBytes },
            ) {}.prepareStagedAttachments(
                emptyList(),
                listOf(uri),
                emptyMap(),
                mapOf(uri to zip),
                allowFileBacked = true,
                staging = FileBackedSendStaging(),
            )
        assertEquals(1, prepared.documents.attachments.size)
        assertTrue(prepared.documents.failures.isEmpty())
    }

    /** Small over-budget raw docs are refused before reading and `copyDraftFiles` enforces the 64 MiB reserve. */
    @Test
    fun smallOverBudgetDocAndCopyDraftFilesEnforceBoundsUpfront() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val engine = FileBackedReplyEngine(draft = null)
            val state = replyAppState(dispatcher, engine.marmot)
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val controller = realAdmissionController(state) { error("over-budget reply must not upload") }
            val zipPick = storedPick("doc-zip", "bundle.zip", "application/zip", ALBUM_VIDEO_BYTES)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord("f3".repeat(32))
                val first = sparseDocPick(tempDir, "part1.bin", ALBUM_VIDEO_BYTES)
                val smallOver = headerOnlyDeclaredDocPick(tempDir, "small-over.bin", 2L * 1024L * 1024L)
                val tightBatch = FileBackedSendLimits(ALBUM_VIDEO_BYTES, ALBUM_VIDEO_BYTES + 1024L)
                assertSendRejected(
                    state,
                    controller,
                    emptyList(),
                    listOf(first, smallOver),
                    emptyMap(),
                    emptyMap(),
                    tightBatch,
                    null,
                    R.string.media_file_too_large,
                )
                val copies = DraftFileCopies()
                val lowSpace = ALBUM_VIDEO_BYTES + FILE_BACKED_DISK_RESERVE_BYTES - 1L
                val copied =
                    engine.marmot.copyDraftFiles(
                        ACCOUNT_REF,
                        GROUP_ID,
                        listOf(zipPick),
                        tempDir.newFolder("low-disk-copy"),
                        copies,
                        usableBytes = { lowSpace },
                    )
                assertFalse("copyDraftFiles must refuse below 64 MiB reserve", copied)
                assertTrue(copies.take().isEmpty())
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Deleting a direct stored-draft reply mid-copy after upload failure cancels `keepDraftFiles` cleanly. */
    @Test
    fun cancellingDirectStoredUploadDuringFailureRecoveryCopyCancelsCopyCleanly() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "f4".repeat(32)
            val body = ByteArray(4096) { 7 }
            val desc = storedDescriptor("doc-big", "archive.bin", "application/octet-stream", body.size.toULong())
            val copyStarted = CountDownLatch(1)
            val releaseCopy = CountDownLatch(1)
            val engine = FileBackedReplyEngine(draftContent("direct", target, desc), mapOf("doc-big" to body))
            engine.failNextDraftUploads = 1
            engine.onReadChunk = { callNumber ->
                // Call 1 is verifySelectedDraftPdfMetadata header check; call 2 is keepDraftFiles after failure.
                if (callNumber == 2) {
                    copyStarted.countDown()
                    check(releaseCopy.await(5, TimeUnit.SECONDS))
                }
            }
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val pick = storedPick("doc-big", "archive.bin", "application/octet-stream", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded = requireNotNull(controller.queueAttachments(listOf(pick), "direct", replyTarget = target))
                val retained = requireNotNull(controller.retainedMediaUploads.get(seeded.key))
                retained.newTransferControl = ::fakeFileTransferControl

                val uploadJob = backgroundScope.launch(dispatcher) { controller.uploadQueued(seeded) }
                awaitLatch(copyStarted, testScheduler)
                assertTrue(controller.deleteMessage(controller.timeline.single().record))
                releaseCopy.countDown()
                uploadJob.join()
                joinMutations(state)

                assertTrue("cancelled bubble must be removed, not failed", controller.timeline.isEmpty())
                assertFalse("cancelled failure copy must not be adopted", retained.ownsDraftCopies)
                assertTrue(
                    "partial failure copy must be cleaned up",
                    uploadSourcesDirectory(state.appContext.cacheDir).list().orEmpty().isEmpty(),
                )
            } finally {
                releaseCopy.countDown()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Retrying an owned-copy mixed reply refuses without writing the 8 MiB inline snapshot into the 64 MiB reserve. */
    @Test
    fun ownedCopyMixedReplyRetryRefusesWhenFreeSpaceWouldBreachReserve() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val engine = FileBackedReplyEngine(draft = null)
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val stagingDir = uploadSourcesDirectory(state.appContext.cacheDir).apply { mkdirs() }
            val ownedZipFile =
                java.io.File(stagingDir, "owned-zip-retry.bin").apply { writeBytes(ByteArray(1024) { 3 }) }
            val zipPick = storedPick("doc-zip", "bundle.zip", "application/zip", 1024L)
            val photoPick = PendingAttachment(ByteArray(8 * 1024 * 1024) { 9 }, "image/jpeg", "photo.jpg")
            val retained = RetainedMediaUpload(listOf(zipPick, photoPick), "retry", replyTarget = "f5".repeat(32))
            retained.adoptDraftCopies(mapOf("doc-zip" to StagedUploadSource(ownedZipFile, 1024L)))
            try {
                assertTrue(retained.ownsDraftCopies)
                val failure =
                    runCatching {
                        controller.withStagedFileUpload(
                            retained::ownedUploadAttachments,
                            retained.caption,
                            usableBytes = { 68L * 1024L * 1024L },
                        ) { error("must not upload when free space would breach 64 MiB reserve") }
                    }.exceptionOrNull()
                assertTrue("expected storage refusal, got $failure", failure is UploadStagingStorageFullException)
                assertEquals(listOf(ownedZipFile.name), stagingDir.list().orEmpty().toList())

                var uploadedCount = 0
                controller.withStagedFileUpload(
                    retained::ownedUploadAttachments,
                    retained.caption,
                    usableBytes = { 128L * 1024L * 1024L },
                ) { request -> uploadedCount = request.attachments.size }
                assertEquals(2, uploadedCount)
            } finally {
                retained.releaseSource()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Sends one reply candidate under scripted [limits]/[usableSpace] and verifies rejection with [expectedToast]. */
    @Suppress("LongParameterList") // Test helper bundling sender inputs, limits, usable space, and expected toast.
    private suspend fun assertSendRejected(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        imageSlots: List<PendingMediaSlot>,
        documentUris: List<Uri>,
        preparedImages: Map<String, PendingAttachment>,
        preparedDocuments: Map<Uri, PendingAttachment>,
        limits: FileBackedSendLimits,
        usableSpace: (() -> Long)?,
        expectedToast: Int,
    ) {
        val rejected = CompletableDeferred<Unit>()
        val sender =
            if (usableSpace == null) {
                ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { limits }) {}
            } else {
                ConversationMediaSender(
                    state,
                    controller,
                    state.appContext,
                    fileBackedLimits = { limits },
                    usableSpace = { usableSpace() },
                ) {}
            }
        sender.sendStagedAttachments(
            imageSlots = imageSlots,
            documentUris = documentUris,
            caption = "",
            preparedImageAttachments = preparedImages,
            preparedDocumentAttachments = preparedDocuments,
            onRejected = { rejected.complete(Unit) },
        )
        rejected.await()
        assertEquals(AppText.Resource(expectedToast), state.toast?.title)
        assertTrue(uploadSourcesDirectory(state.appContext.cacheDir).list().orEmpty().isEmpty())
    }
}
