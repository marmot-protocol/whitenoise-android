package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.minimalMp4Header
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ALBUM_TAG_AND_SLACK_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ALBUM_VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ChunkUploads
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.DRAFT_PHOTO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.IN_MEMORY_DOCUMENT_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.LARGER_VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SCRIPTED_DECLARED_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SENDER_PICKS_AUTHORITY
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SEND_RESERVE_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.STAGED_VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.awaitDeleted
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.awaitPhotoQueuedOrSettled
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.composerSender
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.inMemoryDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.oneAttachmentUpload
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.recordingUploadController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.scriptedDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.senderLimits
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.stagedVideo
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.twoAttachmentUpload
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPick
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Large picks staged to private files go through MDK's file upload with the composer's send semantics. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationFileBackedMediaSendTest {
    /** A mixed album is sent from paths; temporary snapshots and the pick's own file are both gone afterwards. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun mixedAlbumUploadsFromPathsAndDeletesEverySnapshotAfterAcceptance() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val requests = mutableListOf<MediaFileUploadRequestFfi>()
            val controller =
                fileBackedController(state) { request, _ ->
                    requests += request
                    assertTrue(request.attachments.all { java.io.File(it.sourcePath).isFile })
                    twoAttachmentUpload()
                }
            try {
                controller.retryMembers()
                val cover = PendingAttachment(VIDEO_BYTES, "image/jpeg", "cover.jpg")
                controller.sendAttachments(listOf(cover, video), "trip")

                val request = requests.single()
                assertFalse(request.send)
                assertEquals("trip", request.caption)
                assertEquals(listOf("cover.jpg", "clip.mp4"), request.attachments.map { it.fileName })
                val expectedSizes = listOf(VIDEO_BYTES.size.toULong(), STAGED_VIDEO_BYTES.toULong())
                assertEquals(expectedSizes, request.attachments.map { it.expectedSize })
                assertEquals(videoFile.absolutePath, request.attachments[1].sourcePath)
                val coverSnapshot = java.io.File(request.attachments[0].sourcePath)
                assertFalse("the in-memory item's temporary snapshot is call-scoped", coverSnapshot.exists())
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                assertNull(
                    "a file-backed item must not seed the host cache with an empty array",
                    state.cachedMediaPlaintext(mediaCacheKey(ACCOUNT_REF, GROUP_ID, CONFIRMED_MESSAGE_ID, 1)),
                )
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A failed transfer keeps the pick's private snapshot, and Retry uploads the very same file. The failed
     * attempt's bytes are forgotten, and a Retry starts its own count rather than resuming a stale one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedTransferKeepsItsSnapshotAndRetryReusesTheSamePath() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val paths = mutableListOf<String>()
            val progressAtAttemptStart = mutableListOf<FileUploadProgress?>()
            lateinit var controller: ConversationController
            val retained = {
                checkNotNull(state.retainedMediaUploads(ACCOUNT_REF, GROUP_ID).get(controller.timeline.single().id))
            }
            controller =
                fileBackedController(state) { request, _ ->
                    paths += request.attachments.single().sourcePath
                    progressAtAttemptStart += retained().uploadProgress.value
                    retained().reportTransferProgress(STAGED_VIDEO_BYTES)
                    if (paths.size == 1) error("endpoint unavailable") else oneAttachmentUpload()
                }
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(video), null)

                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                assertTrue("a failed send keeps its snapshot for Retry", videoFile.exists())
                val failedProgress = controller.pendingUploadProgress(failed.record.messageIdHex)?.value
                assertNull("a failed send shows no bytes", failedProgress)
                retained().reportTransferProgress(3 * (STAGED_VIDEO_BYTES + 16L))

                controller.retryFailedSend(failed)

                assertEquals("each attempt starts without bytes", listOf(null, null), progressAtAttemptStart)
                assertEquals(listOf(videoFile.absolutePath, videoFile.absolutePath), paths)
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Cancel stops a running transfer before admission, settles the row as cancelled and deletes the pick. */
    @Test
    fun cancelStopsARunningTransferBeforeAdmission() = assertCancelStopsRunningTransfer(holdCommitLock = false)

    /**
     * The production transfer holds the group commit lock that Cancel also needs. Cancel must reach the
     * transfer before waiting for that lock, or the two would wait on each other for the whole upload.
     */
    @Test
    fun cancelReachesATransferThatHoldsTheCommitLock() = assertCancelStopsRunningTransfer(holdCommitLock = true)

    /** Runs one file-backed send until its transfer is running, then cancels it through the bubble's delete. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertCancelStopsRunningTransfer(holdCommitLock: Boolean) =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val transferRunning = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            var published = false
            val transfer: suspend (((() -> Unit)?) -> Unit) -> MediaUploadResultFfi = { register ->
                register { stopped.complete(Unit) }
                transferRunning.complete(Unit)
                stopped.await()
                register(null)
                error("media transfer cancelled")
            }
            val controller =
                fileBackedController(state, publish = { published = true }) { _, register ->
                    if (holdCommitLock) {
                        state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { transfer(register) }
                    } else {
                        transfer(register)
                    }
                }
            try {
                controller.retryMembers()
                val send = launch { controller.sendAttachments(listOf(video), null) }
                transferRunning.await()
                val pending = controller.timeline.single()
                assertEquals(MessageStatus.Pending, pending.status)

                assertTrue(controller.deleteMessageResult(pending.record, presentFailure = false).isSuccess)
                send.join()

                assertTrue(stopped.isCompleted)
                assertFalse(published)
                assertTrue("a cancelled send leaves no row, failed or pending", controller.timeline.isEmpty())
                assertNull("a cancelled send is not reported as a failure", state.toast)
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A reply keeps every attachment in memory; a file-backed item is refused before any row exists. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun replyRefusesAFileBackedItemWhileAnOrdinarySendQueuesIt() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val controller = fileBackedController(state) { _, _ -> error("nothing is uploaded") }
            try {
                controller.retryMembers()
                assertNull(
                    controller.queueAttachments(
                        listOf(video),
                        caption = null,
                        replyTarget = "e1".repeat(32),
                        replyVersion = controller.replySelectionVersion,
                    ),
                )
                assertTrue(controller.timeline.isEmpty())
                assertEquals(
                    "the refusal names the size, not a draft conflict",
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.media_file_too_large),
                    state.toast?.title,
                )
                assertTrue("a refused pick stays with its caller", checkNotNull(video.sourceFile).file.exists())

                assertTrue(controller.queueAttachments(listOf(video), caption = null, replyTarget = null) != null)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Once the upload has its references, the snapshot goes even while MDK still owns the unpublished send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun uploadedSnapshotIsReleasedWhileTheSendIsStillPending() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val controller =
                fileBackedController(state, publishSummary = { acceptedPendingSummary() }) { _, _ ->
                    oneAttachmentUpload()
                }
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(video), null)

                assertEquals(
                    "the accepted-pending send keeps its retained entry",
                    1,
                    state.retainedMediaUploads(ACCOUNT_REF, GROUP_ID).size(),
                )
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** In-memory sends that overflow the retained heap evict each other, never a failed file-backed send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedFileBackedSendSurvivesHeapPressureAndRetriesFromItsSnapshot() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val paths = mutableListOf<String>()
            val controller =
                fileBackedController(state) { request, _ ->
                    paths += request.attachments.single().sourcePath
                    if (paths.size == 1) error("endpoint unavailable") else oneAttachmentUpload()
                }
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(video), null)
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)

                val first = controller.queueAttachments(listOf(inMemoryDocument("first.pdf")), caption = null)
                controller.queueAttachments(listOf(inMemoryDocument("second.pdf")), caption = null)

                assertTrue(controller.pendingAttachmentsList(failed.record.messageIdHex).isNotEmpty())
                assertTrue(videoFile.exists())
                assertTrue(
                    "the older in-memory send made room",
                    controller.pendingAttachmentsList(checkNotNull(first).tempId).isEmpty(),
                )
                controller.retryFailedSend(failed)
                assertEquals(listOf(videoFile.absolutePath, videoFile.absolutePath), paths)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Cancel pressed while the send waits behind another upload for the commit lock is kept, so the send
     * never transfers once it gets the lock and nothing is published.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelWhileWaitingBehindAnotherUploadStopsItBeforeAnyTransfer() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val waitingForLock = CompletableDeferred<Unit>()
            var transfers = 0
            var published = false
            val controller =
                fileBackedController(state, publish = { published = true }) { _, register ->
                    waitingForLock.complete(Unit)
                    state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) {
                        var stopped = false
                        register { stopped = true }
                        register(null)
                        if (stopped) error("media transfer cancelled")
                        transfers += 1
                        oneAttachmentUpload()
                    }
                }
            val otherUploadDone = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                val otherUpload =
                    launch {
                        state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { otherUploadDone.await() }
                    }
                runCurrent()
                val send = launch { controller.sendAttachments(listOf(video), null) }
                waitingForLock.await()
                val pending = controller.timeline.single()
                val cancel = async { controller.deleteMessageResult(pending.record, presentFailure = false) }
                runCurrent()

                otherUploadDone.complete(Unit)
                otherUpload.join()
                send.join()

                assertTrue(cancel.await().isSuccess)
                assertEquals(0, transfers)
                assertFalse(published)
                assertTrue(controller.timeline.isEmpty())
                assertNull(state.toast)
                awaitDeleted(videoFile)
            } finally {
                otherUploadDone.complete(Unit)
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A large document picked in the composer is staged privately, sent from its path and deleted once sent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerSendStagesALargeDocumentAndDeletesItOnceSent() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uri = scriptedDocument(state)
            val uploaded = CompletableDeferred<String>()
            val controller =
                fileBackedController(state) { request, _ ->
                    val path = request.attachments.single().sourcePath
                    assertTrue(java.io.File(path).isFile)
                    uploaded.complete(path)
                    oneAttachmentUpload()
                }
            val sender = composerSender(state, controller)
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(imageSlots = emptyList(), documentUris = listOf(uri), caption = "")

                val staged = java.io.File(uploaded.await())
                assertEquals(
                    uploadSourcesDirectory(state.appContext.cacheDir).canonicalFile,
                    staged.parentFile?.canonicalFile,
                )
                awaitDeleted(staged) { testScheduler.advanceUntilIdle() }
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A draft photo picked with a large video no longer shares the video's album: the collection plan sends the
     * video alone first (#2576), so the album never spends its ciphertext bound and nothing is left out.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aDraftPhotoPickedWithALargeVideoSendsInItsOwnMessage() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val video = scriptedPick(state, "clip.mp4", "video/mp4", ALBUM_VIDEO_BYTES)
            val photo = scriptedPick(state, "photo.jpg", "image/jpeg", DRAFT_PHOTO_BYTES.toLong())
            val uploaded = ChunkUploads()
            // The prepared draft photo goes up from memory once the video has been sent.
            val controller =
                fileBackedController(state, inMemoryUpload = { acceptedUploadResult(1) }) { request, _ ->
                    uploaded.record(request.attachments.map { it.fileName })
                    oneAttachmentUpload()
                }
            val albumLimits =
                FileBackedSendLimits(
                    perFileBytes = ALBUM_VIDEO_BYTES,
                    batchCiphertextBytes = ALBUM_VIDEO_BYTES + ALBUM_TAG_AND_SLACK_BYTES,
                )
            val sender =
                ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { albumLimits }) {}
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("video", video), PendingMediaSlot("photo", photo)),
                    documentUris = emptyList(),
                    caption = "",
                    preparedImageAttachments = mapOf("photo" to draftPhoto()),
                )

                val videoName = uploaded.first.await().single()
                assertTrue(videoName.matches(Regex("capture_\\d+\\.mp4")))
                val photoState = awaitPhotoQueuedOrSettled(state)
                assertTrue("the photo is not left out", photoState != CollectionItemState.SKIPPED)
                assertNull("no pick is refused or left out", state.toast)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A draft photo after a large video is its own chunk now (#2576), prepared only after the video's upload has
     * released its staged copy, so it no longer competes with the video for disk and the video sends first
     * without a storage notice.
     */
    @Test
    fun aDraftPhotoWhoseCopiesDoNotFitBesideALargeVideoSendsAfterIt() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val video = scriptedPick(state, "clip.mp4", "video/mp4", ALBUM_VIDEO_BYTES)
            val photo = scriptedPick(state, "photo.jpg", "image/jpeg", DRAFT_PHOTO_BYTES.toLong())
            val uploaded = ChunkUploads()
            // The prepared draft photo goes up from memory once the video has been sent.
            val controller =
                fileBackedController(state, inMemoryUpload = { acceptedUploadResult(1) }) { request, _ ->
                    uploaded.record(request.attachments.map { it.fileName })
                    oneAttachmentUpload()
                }
            val roomyLimits =
                FileBackedSendLimits(perFileBytes = ALBUM_VIDEO_BYTES, batchCiphertextBytes = 4 * ALBUM_VIDEO_BYTES)
            // The video's two copies fit with less to spare than the photo's two copies need.
            val initialFree = SEND_RESERVE_BYTES + 2 * ALBUM_VIDEO_BYTES + DRAFT_PHOTO_BYTES
            val stagingDirectory = uploadSourcesDirectory(state.appContext.cacheDir)
            val alreadyStaged = stagedBytes(stagingDirectory)
            val usableSpace: (java.io.File) -> Long = { initialFree - (stagedBytes(stagingDirectory) - alreadyStaged) }
            val sender =
                ConversationMediaSender(
                    state,
                    controller,
                    state.appContext,
                    fileBackedLimits = { roomyLimits },
                    usableSpace = usableSpace,
                ) {}
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("video", video), PendingMediaSlot("photo", photo)),
                    documentUris = emptyList(),
                    caption = "",
                    preparedImageAttachments = mapOf("photo" to draftPhoto()),
                )

                val videoName = uploaded.first.await().single()
                assertTrue(videoName.matches(Regex("capture_\\d+\\.mp4")))
                val photoState = awaitPhotoQueuedOrSettled(state)
                assertTrue("the photo is not left out", photoState != CollectionItemState.SKIPPED)
                assertNull("no pick is refused or left out", state.toast)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * The album and a large document picked together are separate chunks of one collection (#2576). The
     * document is staged only after the album's upload, so the album sends first and no storage notice is
     * raised for a copy the album no longer holds.
     */
    @Test
    fun aLargeDocumentSendsAfterTheVideoWithoutAStorageNotice() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val document = scriptedDocument(state)
            val video = scriptedPick(state, "clip.mp4", "video/mp4", LARGER_VIDEO_BYTES)
            val uploaded = ChunkUploads()
            val controller =
                fileBackedController(state) { request, _ ->
                    uploaded.record(request.attachments.map { it.fileName })
                    oneAttachmentUpload()
                }
            // After the video lands there is room for the document's two copies alone, but not for its
            // snapshot beside the video's larger upload: 40 + 48 MiB are needed and 1 byte less is free.
            val initialFree = SEND_RESERVE_BYTES + 2 * LARGER_VIDEO_BYTES + SCRIPTED_DECLARED_BYTES - 1L
            val stagingDirectory = uploadSourcesDirectory(state.appContext.cacheDir)
            val alreadyStaged = stagedBytes(stagingDirectory)
            val usableSpace: (java.io.File) -> Long = { initialFree - (stagedBytes(stagingDirectory) - alreadyStaged) }
            val sender =
                ConversationMediaSender(
                    state,
                    controller,
                    state.appContext,
                    fileBackedLimits = ::senderLimits,
                    usableSpace = usableSpace,
                ) {}
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("video", video)),
                    documentUris = listOf(document),
                    caption = "",
                )

                val videoName = uploaded.first.await().single()
                assertTrue(videoName.matches(Regex("capture_\\d+\\.mp4")))
                assertEquals(1, uploaded.second.await().size)
                assertNull("no pick is refused or left out", state.toast)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Bytes of every snapshot currently written under [directory]. */
    private fun stagedBytes(directory: java.io.File): Long = directory.walk().filter { it.isFile }.sumOf { it.length() }

    /** A photo the composer already prepared and kept in memory for its native draft. */
    private fun draftPhoto(): PendingAttachment {
        val bytes = ByteArray(DRAFT_PHOTO_BYTES) { 1 }
        return PendingAttachment(bytes, "image/jpeg", "photo.jpg")
    }

    /**
     * Publishes one sparse provider file of [size] bytes under [name] and returns its content Uri. A video starts
     * with a minimal movie header, so the metadata scrubber accepts it and its media data is the sparse rest.
     */
    private fun scriptedPick(
        state: WhiteNoiseAppState,
        name: String,
        mediaType: String,
        size: Long,
    ): android.net.Uri {
        val file = java.io.File(state.appContext.cacheDir, "sender-$name-${System.nanoTime()}")
        java.io.RandomAccessFile(file, "rw").use { output ->
            if (mediaType.startsWith("video/")) output.write(minimalMp4Header(size))
            output.setLength(size)
        }
        ScriptedPickProvider.picks[name] = ScriptedPick(file, mediaType, size)
        return android.net.Uri.parse("content://$SENDER_PICKS_AUTHORITY/$name")
    }

    /** A reply keeps picks in memory, so a large document is refused with the size notice, not a draft conflict. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerReplyRefusesALargeDocumentWithTheSizeNotice() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uri = scriptedDocument(state)
            val controller = fileBackedController(state) { _, _ -> error("nothing is uploaded") }
            val sender = composerSender(state, controller)
            val rejected = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                controller.replyingTo =
                    TimelineProjector
                        .toAppMessageRecord(projectedMediaMessage(1uL, mediaReference()))
                        .copy(messageIdHex = "e1".repeat(32))
                sender.sendStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(uri),
                    caption = "",
                    onRejected = { rejected.complete(Unit) },
                )

                rejected.await()
                assertEquals(
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.media_file_too_large),
                    state.toast?.title,
                )
                assertTrue(controller.timeline.isEmpty())
                assertTrue(uploadSourcesDirectory(state.appContext.cacheDir).list().orEmpty().isEmpty())
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Two documents picked together that cannot share the in-memory budget are both sent, not just the first. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerSendsTwoLargeDocumentsPickedTogether() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val picks =
                listOf("first.bin", "second.bin").map {
                    scriptedPick(state, it, "application/octet-stream", IN_MEMORY_DOCUMENT_BYTES.toLong())
                }
            val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
            val bothSent = CompletableDeferred<Unit>()
            val controller = recordingUploadController(state, sent, bothSent)
            try {
                controller.retryMembers()
                composerSender(state, controller).sendStagedAttachments(emptyList(), picks, caption = "")

                bothSent.await()
                assertEquals(listOf("first.bin", "second.bin"), sent.sorted())
                assertTrue(controller.timeline.none { it.status == MessageStatus.Failed })
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }
}
