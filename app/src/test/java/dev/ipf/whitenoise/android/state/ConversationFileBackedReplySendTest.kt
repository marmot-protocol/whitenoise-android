package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ALBUM_VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SENDER_PICKS_AUTHORITY
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.awaitDeleted
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.composerSender
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.senderLimits
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.GENUINE_LARGE_FILE_BYTES
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.awaitLatch
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.draftContent
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.fileUploadResult
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.headerOnlyDeclaredDocPick
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.realAdmissionController
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.replyAppState
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.replyRecord
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.sparseDocPick
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedDescriptor
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedPick
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import dev.ipf.whitenoise.android.ui.conversation.StagedMediaSendCompletion
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_DISK_RESERVE_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-end lifecycle verification for #5848: genuine >32 MiB fresh replies, stored-draft replies, rollback/Retry,
 * strict `consumingDraft` equivalence (scrubbed PDFs, duplicate stored picks, fresh file + saved caption), shared
 * single-message disk/ciphertext budgets, mid-copy cancellation, fail-closed copy errors, and owned-send recovery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationFileBackedReplySendTest {
    @get:Rule val tempDir = TemporaryFolder()

    /** A genuine 33 MiB sparse document reply stages to disk, uploads from path, and admits as a prepared reply. */
    @Test
    fun fresh33MiBDocumentReplyUploadsFromDiskAndAdmitsThroughPreparedReply() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "e1".repeat(32)
            val engine = FileBackedReplyEngine(draft = null)
            val state = replyAppState(dispatcher, engine.marmot)
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val uri = sparseDocPick(tempDir, "large-33m.bin", GENUINE_LARGE_FILE_BYTES)
            val uploadedPath = CompletableDeferred<String>()
            val controller =
                realAdmissionController(state) { request ->
                    assertFalse("upload itself must not admit", request.send)
                    val item = request.attachments.single()
                    assertEquals(GENUINE_LARGE_FILE_BYTES.toULong(), item.expectedSize)
                    val file = File(item.sourcePath)
                    assertEquals(GENUINE_LARGE_FILE_BYTES, file.length())
                    uploadedPath.complete(item.sourcePath)
                    fileUploadResult(request)
                }
            val accepted = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                composerSender(state, controller).sendStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(uri),
                    caption = "see 33 MiB file",
                    onAccepted = { accepted.complete(Unit) },
                )
                val staged = File(uploadedPath.await())
                accepted.await()
                assertEquals(
                    uploadSourcesDirectory(state.appContext.cacheDir).canonicalFile,
                    staged.parentFile?.canonicalFile,
                )
                assertEquals(target, engine.admittedReplyTarget)
                assertEquals("see 33 MiB file", engine.admittedCaption)
                assertNull("null native draft must not pass a consuming revision", engine.admittedConsuming)
                assertFalse("null draft must not be saved", "saveInputs" in engine.calls)
                assertFalse("ordinary send must not run for replies", "sendPreparedMedia" in engine.calls)
                assertNull("replyingTo clears once accepted", controller.replyingTo)
                awaitDeleted(staged) { testScheduler.advanceUntilIdle() }
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Stored >32 MiB draft file reply runs through `queueAttachments` + `uploadQueued` with 0 inline reads. */
    @Test
    fun storedLargeFileReplyEndToEndQueueUploadAdmitsThroughPreparedReply() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "e2".repeat(32)
            val body = ByteArray(1024) { 7 }
            val desc = storedDescriptor("doc-big", "archive.bin", "application/octet-stream", body.size.toULong())
            val engine = FileBackedReplyEngine(draftContent("large report", null, desc), mapOf("doc-big" to body))
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val pick = storedPick("doc-big", "archive.bin", "application/octet-stream", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded =
                    requireNotNull(
                        controller.queueAttachments(
                            attachments = listOf(pick),
                            caption = "large report",
                            replyTarget = target,
                        ),
                    )
                val retained = requireNotNull(controller.retainedMediaUploads.get(seeded.key))
                retained.newTransferControl = ::fakeFileTransferControl
                assertFalse("replies own their own draft lifecycle", retained.tracksDraftAcceptance)
                assertEquals(listOf(MessageDraftAttachmentInputFfi.Retained("doc-big")), engine.savedInputs)
                val stagedRevision = engine.revision

                controller.uploadQueued(seeded)
                joinMutations(state)

                assertFalse("must never load stored file inline", "readInline" in engine.calls)
                assertEquals(listOf("doc-big"), engine.uploadedDraftIds)
                assertSame(stagedRevision, engine.uploadDraftRevision)
                assertEquals(target, engine.admittedReplyTarget)
                assertEquals("large report", engine.admittedCaption)
                assertSame(stagedRevision, engine.admittedConsuming)
                assertFalse("must not take non-reply stored-draft arm", "sendPreparedMedia" in engine.calls)
                assertNull("unchanged stored reply draft must be consumed", engine.currentDraft)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Failure -> rollback -> target switch -> `retryFailedSend` uploads owned copy and keeps moved draft. */
    @Test
    fun storedLargeFileReplyFailureRollbackAndRetryPreservesMovedDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val targetA = "e3".repeat(32)
            val targetB = "e4".repeat(32)
            val body = ByteArray(2048) { 9 }
            val desc = storedDescriptor("doc-big", "video.mp4", "video/mp4", body.size.toULong())
            val engine = FileBackedReplyEngine(draftContent("keep me", null, desc), mapOf("doc-big" to body))
            engine.failNextDraftUploads = 1
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val sender = composerSender(state, controller)
            val pick = storedPick("doc-big", "video.mp4", "video/mp4", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded =
                    requireNotNull(controller.queueAttachments(listOf(pick), "keep me", replyTarget = targetA))
                val retained = requireNotNull(controller.retainedMediaUploads.get(seeded.key))
                retained.newTransferControl = ::fakeFileTransferControl

                sender.settleStagedUpload(
                    listOf(seeded),
                    releases = null,
                    pendingClear = null,
                    isReply = true,
                    completion = StagedMediaSendCompletion({}, {}, {}),
                )
                joinMutations(state)

                assertTrue("failed stored reply must own private retry copy", retained.ownsDraftCopies)
                assertNull("rollback restores prior null reply target", engine.currentDraft?.replyToMessageIdHex)
                assertEquals(listOf("doc-big"), engine.currentDraft?.mediaAttachments?.map { it.id })
                val copyFile = checkNotNull(retained.ownedUploadAttachments().single().sourceFile).file
                assertTrue("owned copy must exist before Retry", copyFile.isFile)

                engine.saveExternal(content = "keep me", replyTo = targetB)
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)

                assertEquals(targetA, engine.admittedReplyTarget)
                assertTrue("Retry must upload owned copy", "uploadFiles" in engine.calls)
                assertEquals(targetB, engine.currentDraft?.replyToMessageIdHex)
                assertEquals(listOf("doc-big"), engine.currentDraft?.mediaAttachments?.map { it.id })
                awaitDeleted(copyFile) { testScheduler.advanceUntilIdle() }
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A scrubbed stored PDF skips native `consumingDraft` (no `InvalidMessageDraft`) and clears the draft. */
    @Test
    fun scrubbedStoredPdfReplyAdmitsWithoutInvalidMessageDraftAndClearsDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            assertTrue(PdfMetadataScrubber.inspect(rawPdf) is PdfMetadataResult.Removable)
            val target = "e5".repeat(32)
            val desc = storedDescriptor("doc-pdf", "report.pdf", "application/pdf", rawPdf.size.toULong())
            val engine = FileBackedReplyEngine(draftContent("review pdf", null, desc), mapOf("doc-pdf" to rawPdf))
            val state = replyAppState(dispatcher, engine.marmot)
            val uploadedBytes = CompletableDeferred<ByteArray>()
            val controller =
                realAdmissionController(state) { request ->
                    uploadedBytes.complete(File(request.attachments.single().sourcePath).readBytes())
                    fileUploadResult(request)
                }
            val pdfUri = Uri.fromFile(tempDir.newFile("placeholder.pdf"))
            val prepared = mapOf(pdfUri to storedPick("doc-pdf", "report.pdf", "application/pdf", rawPdf.size.toLong()))
            val accepted = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { senderLimits() }) {}
                    .sendStagedAttachments(
                        imageSlots = emptyList(),
                        documentUris = listOf(pdfUri),
                        caption = "review pdf",
                        preparedDocumentAttachments = prepared,
                        onAccepted = { accepted.complete(Unit) },
                    )
                val uploaded = uploadedBytes.await()
                accepted.await()
                joinMutations(state)

                assertFalse("uploaded PDF must be scrubbed", rawPdf.contentEquals(uploaded))
                assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(uploaded))
                assertEquals(target, engine.admittedReplyTarget)
                assertNull("scrubbed PDF must pass consumingDraft = null", engine.admittedConsuming)
                assertNull("post-acceptance cleanup must clear unchanged draft", engine.currentDraft)
                assertFalse("must not read stored PDF inline", "readInline" in engine.calls)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Duplicate stored picks `[doc, doc]` route to owned copies, pass `consumingDraft = null`, and clear draft. */
    @Test
    fun duplicateStoredDocumentReplyUsesOwnedCopiesWithoutInvalidMessageDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "e6".repeat(32)
            val body = ByteArray(1024) { 3 }
            val docId = "${DOCUMENT_ATTACHMENT_ID_PREFIX}shared-1"
            val desc = storedDescriptor(docId, "spec.bin", "application/octet-stream", body.size.toULong())
            val engine = FileBackedReplyEngine(draftContent("two copies", target, desc), mapOf(docId to body))
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val pick = storedPick(docId, "spec.bin", "application/octet-stream", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded =
                    requireNotNull(controller.queueAttachments(listOf(pick, pick), "two copies", replyTarget = target))
                val retained = requireNotNull(controller.retainedMediaUploads.get(seeded.key))
                retained.newTransferControl = ::fakeFileTransferControl
                assertFalse(
                    "duplicate stored picks cannot upload directly from draft",
                    retained.uploadsDirectlyFromDraft,
                )
                assertNull("duplicate stored picks must not request native consumption", retained.replyRevision)
                assertTrue("non-consuming reply still protects active native draft", retained.hasActiveReplyDraft)

                controller.uploadQueued(seeded)
                joinMutations(state)

                assertFalse("must never call uploadMessageDraftAttachments", "uploadDraft" in engine.calls)
                assertEquals(1, engine.uploadedFileRequests.size)
                val uploadedCount =
                    engine.uploadedFileRequests
                        .single()
                        .attachments.size
                assertEquals(2, uploadedCount)
                assertEquals(target, engine.admittedReplyTarget)
                assertNull("duplicate reply must pass consumingDraft = null", engine.admittedConsuming)
                assertNull("post-acceptance cleanup must clear unchanged draft", engine.currentDraft)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A fresh file-backed attachment alongside a saved caption passes `consumingDraft = null` and clears the draft. */
    @Test
    fun freshFileBackedReplyWithSavedCaptionAdmitsWithoutInvalidMessageDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "e7".repeat(32)
            val engine = FileBackedReplyEngine(draftContent("saved caption", null))
            val state = replyAppState(dispatcher, engine.marmot)
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val uri = sparseDocPick(tempDir, "fresh-33m.bin", GENUINE_LARGE_FILE_BYTES)
            val controller = realAdmissionController(state) { request -> fileUploadResult(request) }
            val accepted = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                composerSender(state, controller).sendStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(uri),
                    caption = "saved caption",
                    onAccepted = { accepted.complete(Unit) },
                )
                accepted.await()
                joinMutations(state)

                assertEquals(target, engine.admittedReplyTarget)
                assertEquals("saved caption", engine.admittedCaption)
                assertNull(
                    "unstaged fresh file + saved caption must pass consumingDraft = null",
                    engine.admittedConsuming,
                )
                assertNull("post-acceptance cleanup must clear unchanged caption draft", engine.currentDraft)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Shared single-message budget refuses over-batch and low-disk 2nd documents BEFORE opening their streams. */
    @Test
    fun multiDocumentReplyEnforcesBatchAndDiskBudgetBeforeOpeningSecondFile() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val state = replyAppState(dispatcher, FileBackedReplyEngine(draft = null).marmot)
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val first = sparseDocPick(tempDir, "part1.bin", ALBUM_VIDEO_BYTES)
            val headerOnlySecond = headerOnlyDeclaredDocPick(tempDir, "part2.bin", ALBUM_VIDEO_BYTES)
            val controller = realAdmissionController(state) { error("over-budget reply must not upload") }
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord("e8".repeat(32))
                val tightBatch = FileBackedSendLimits(ALBUM_VIDEO_BYTES, ALBUM_VIDEO_BYTES + 1024L)
                assertBudgetRejection(
                    state,
                    controller,
                    listOf(first, headerOnlySecond),
                    tightBatch,
                    null,
                    R.string.media_file_too_large,
                )
                val roomForOneOnly = ALBUM_VIDEO_BYTES * 2L + FILE_BACKED_DISK_RESERVE_BYTES + 4096L
                val wideBatch = FileBackedSendLimits(ALBUM_VIDEO_BYTES, ALBUM_VIDEO_BYTES * 3L)
                assertBudgetRejection(
                    state,
                    controller,
                    listOf(first, headerOnlySecond),
                    wideBatch,
                    { roomForOneOnly },
                    R.string.share_import_storage,
                )
                val stagedDir = uploadSourcesDirectory(state.appContext.cacheDir)
                val inMemoryDoc = sparseDocPick(tempDir, "small.bin", 1024L * 1024L)
                val dynamicFree: () -> Long = {
                    val files = stagedDir.listFiles().orEmpty()
                    val written = files.sumOf { it.length() }
                    (roomForOneOnly - written).coerceAtLeast(0L)
                }
                assertBudgetRejection(
                    state,
                    controller,
                    listOf(first, inMemoryDoc),
                    wideBatch,
                    dynamicFree,
                    R.string.share_import_storage,
                )
                assertTrue(stagedDir.list().orEmpty().isEmpty())
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Sends [documentUris] under [limits]/[usableSpace] and asserts rejection with [expectedToast] and clean dir. */
    @Suppress("LongParameterList") // Test helper binding app state, controller, picks, limits, and expected toast.
    private suspend fun assertBudgetRejection(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        documentUris: List<Uri>,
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
            imageSlots = emptyList(),
            documentUris = documentUris,
            caption = "",
            onRejected = { rejected.complete(Unit) },
        )
        rejected.await()
        assertEquals(AppText.Resource(expectedToast), state.toast?.title)
        assertTrue(uploadSourcesDirectory(state.appContext.cacheDir).list().orEmpty().isEmpty())
    }

    /** Deleting a pending non-direct stored reply mid-copy cancels `keepDraftFiles` via `untilSendCancelled`. */
    @Test
    fun cancellingMixedStoredReplyDuringCopyCancelsCleanlyWithoutUploading() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "e9".repeat(32)
            val body = ByteArray(4096) { 5 }
            val docId = "${DOCUMENT_ATTACHMENT_ID_PREFIX}cancel-1"
            val desc = storedDescriptor(docId, "big.bin", "application/octet-stream", body.size.toULong())
            val copyStarted = CountDownLatch(1)
            val releaseCopy = CountDownLatch(1)
            val engine = FileBackedReplyEngine(draftContent("", target, desc), mapOf(docId to body))
            engine.onReadChunk = {
                copyStarted.countDown()
                check(releaseCopy.await(5, TimeUnit.SECONDS))
            }
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val pick = storedPick(docId, "big.bin", "application/octet-stream", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded = requireNotNull(controller.queueAttachments(listOf(pick, pick), null, replyTarget = target))
                requireNotNull(controller.retainedMediaUploads.get(seeded.key)).newTransferControl =
                    ::fakeFileTransferControl
                val uploadJob = backgroundScope.launch(dispatcher) { controller.uploadQueued(seeded) }
                awaitLatch(copyStarted, testScheduler)
                assertTrue(controller.deleteMessage(controller.timeline.single().record))
                releaseCopy.countDown()
                uploadJob.join()
                joinMutations(state)

                assertFalse("cancelled copy must not upload", "uploadFiles" in engine.calls)
                assertFalse("cancelled copy must not admit", "sendPreparedMediaReply" in engine.calls)
                assertTrue(
                    "no staged copy leaks on cancel",
                    uploadSourcesDirectory(state.appContext.cacheDir).list().orEmpty().isEmpty(),
                )
            } finally {
                releaseCopy.countDown()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** When copying fails for a non-direct stored reply, it fails closed without falling through to draft upload. */
    @Test
    fun nonDirectStoredReplyCopyFailureFailsClosedWithoutFallingThroughToDraftUpload() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "ea".repeat(32)
            val body = ByteArray(1024) { 4 }
            val docId = "${DOCUMENT_ATTACHMENT_ID_PREFIX}fail-copy"
            val desc = storedDescriptor(docId, "spec.bin", "application/octet-stream", body.size.toULong())
            val engine = FileBackedReplyEngine(draftContent("", target, desc), mapOf(docId to body))
            engine.failDraftChunkRead = true
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val pick = storedPick(docId, "spec.bin", "application/octet-stream", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded = requireNotNull(controller.queueAttachments(listOf(pick, pick), null, replyTarget = target))
                requireNotNull(controller.retainedMediaUploads.get(seeded.key)).newTransferControl =
                    ::fakeFileTransferControl
                controller.uploadQueued(seeded)
                joinMutations(state)

                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                assertFalse("must never fall through to uploadComposerDraftFiles", "uploadDraft" in engine.calls)
                assertFalse("must never upload copies that failed", "uploadFiles" in engine.calls)
                assertFalse("must never admit on copy failure", "sendPreparedMediaReply" in engine.calls)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Owned-send recovery for a stored-file reply cleans sent rows under `withDraftLock`, not standalone cleanup. */
    @Test
    fun storedFileReplyOwnedSendRecoveryOnRetryCleansDraftUnderDraftLock() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "eb".repeat(32)
            val body = ByteArray(1024) { 8 }
            val desc = storedDescriptor("doc-big", "clip.mp4", "video/mp4", body.size.toULong())
            val added = storedDescriptor("doc-new", "next.bin", "application/octet-stream", 512uL)
            val engine = FileBackedReplyEngine(draftContent("initial", null, desc), mapOf("doc-big" to body))
            val state = replyAppState(dispatcher, engine.marmot)
            val controller = realAdmissionController(state)
            val sender = composerSender(state, controller)
            val pick = storedPick("doc-big", "clip.mp4", "video/mp4", body.size.toLong())
            try {
                controller.retryMembers()
                val seeded = requireNotNull(controller.queueAttachments(listOf(pick), "initial", replyTarget = target))
                requireNotNull(controller.retainedMediaUploads.get(seeded.key)).newTransferControl =
                    ::fakeFileTransferControl
                engine.onAdmitReply = {
                    engine.onAdmitReply = null
                    engine.saveExternal("next message", replyTo = target, append = listOf(added))
                    engine.localSendStatusHandler = { error("transient status probe failure") }
                    throw MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL)
                }

                sender.settleStagedUpload(
                    listOf(seeded),
                    releases = null,
                    pendingClear = null,
                    isReply = true,
                    completion = StagedMediaSendCompletion({}, {}, {}),
                )
                joinMutations(state)
                assertEquals(2, engine.currentDraft?.mediaAttachments?.size)

                engine.localSendStatusHandler = {
                    LocalSendStatusFfi.Completed(pendingLocalSend(listOf("confirmed-reply")))
                }
                engine.onAdmitReply = { error("owned-send recovery must not re-admit") }
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)

                assertEquals("next message", engine.currentDraft?.content)
                assertNull("carried temporary reply target must be cleared", engine.currentDraft?.replyToMessageIdHex)
                assertEquals(listOf("doc-new"), engine.currentDraft?.mediaAttachments?.map { it.id })
                assertFalse("stored reply recovery must never read inline bytes", "readInline" in engine.calls)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }
}
