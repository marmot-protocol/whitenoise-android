package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.FileBackedDraftNative
import dev.ipf.whitenoise.android.media.editor.InMemoryEditorPayloads
import dev.ipf.whitenoise.android.media.editor.InMemoryEditorStrings
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MarmotMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStageResult
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStager
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.inspectComposerPdf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Regression tests for batch ordering, sibling send/PDF/restore stalls, duplicate lease safety, and file cleanup. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationDraftProviderStallRegressionTest {
    private var fileSeq = 0
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tempFiles = mutableListOf<File>()

    /** Registers [StallablePickProvider] and clears temporary upload snapshots. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Releases any held provider latches and temporary files after each test. */
    @After
    fun tearDown() {
        StallablePickProvider.releaseAll()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Picking 20 healthy items (above the old 16-thread ceiling) succeeds with zero timeouts in exact shelf order. */
    @Test
    fun largeHealthyBatchOverSixteenItemsPreparesInExactShelfOrder() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, gateway, owner ->
            val uris =
                (0 until LARGE_BATCH_COUNT).map { index ->
                    val name = "doc-%02d.txt".format(index)
                    val delayMs = if (index < 3) (3 - index) * 15L else 0L
                    registerEntry(name, "text/plain", "payload-$index".toByteArray(), openDelayMs = delayMs)
                }

            owner.updateInputs(emptyList(), uris, ACCOUNT)
            owner.restorePersistedAttachments()
            owner.prepareMissingAttachments()
            app.awaitMutations()

            assertFalse(owner.isPreparing)
            assertNull("healthy batch must not show timeout notice", app.transientNotice)
            assertEquals(LARGE_BATCH_COUNT, owner.preparedDocumentAttachments().size)
            val savedNames = gateway.current?.mediaAttachments?.map { it.fileName }
            assertEquals((0 until LARGE_BATCH_COUNT).map { "doc-%02d.txt".format(it) }, savedNames)
        }

    /** PDF inspection and collection size planning never hang on a stalled provider. */
    @Test
    fun pdfInspectionAndCollectionSizePlanningDoNotStallOnHungProvider() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { _, _, _, _ ->
            val release = CountDownLatch(1)
            val stalledTextUri =
                registerEntry(
                    "stalled.txt",
                    "text/plain",
                    "slow".toByteArray(),
                    release = release,
                    stallOnGetType = true,
                    stallOnQuery = true,
                )
            val stalledPdfUri =
                registerEntry(
                    "stalled.pdf",
                    "application/pdf",
                    "%PDF".toByteArray(),
                    release = release,
                    stallOnGetType = true,
                )
            val healthyDocUri = registerEntry("healthy.txt", "text/plain", "hello-send".toByteArray())

            assertEquals(
                PdfMetadataResult.NotPdf,
                inspectComposerPdf(context, stalledTextUri, "stalled.txt", providerReadTimeoutMs = SHORT_TIMEOUT_MS),
            )
            assertEquals(
                PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported),
                inspectComposerPdf(context, stalledPdfUri, "stalled.pdf", providerReadTimeoutMs = SHORT_TIMEOUT_MS),
            )

            val request =
                CollectionSendRequest(
                    emptyList(),
                    listOf(stalledTextUri, healthyDocUri),
                    "hello",
                    emptyMap(),
                    emptyMap(),
                    null,
                    emptySet(),
                    null,
                ) { true }
            val sizes = resolveCollectionItemSizes(context, request, providerReadTimeoutMs = SHORT_TIMEOUT_MS)
            assertNull("stalled URI size must time out cleanly", sizes[stalledTextUri])
            assertEquals("hello-send".length.toLong(), sizes[healthyDocUri])
            release.countDown()
        }

    /** Send fallback never hangs on a retained stalled visual pick alongside a healthy document. */
    @Test
    fun sendFallbackDoesNotStallOnRetainedHungVisualPick() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, owner ->
            val release = CountDownLatch(1)
            val stalledVideoUri =
                registerEntry("stalled.mp4", "video/mp4", byteArrayOf(1, 2), release = release, stallOnGetType = true)
            val healthyDocUri = registerEntry("healthy.txt", "text/plain", "hello-send".toByteArray())

            owner.updateInputs(emptyList(), listOf(healthyDocUri), ACCOUNT)
            owner.restorePersistedAttachments()
            owner.prepareMissingAttachments()
            app.awaitMutations()
            val sender =
                ConversationMediaSender(
                    app,
                    controller,
                    context,
                    fileBackedLimits = { null },
                    providerReadTimeoutMs = SHORT_TIMEOUT_MS,
                ) {}
            val prepared =
                sender.prepareStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("stalled-v", stalledVideoUri)),
                    documentUris = listOf(healthyDocUri),
                    preparedImageAttachments = emptyMap(),
                    preparedDocumentAttachments = owner.preparedDocumentAttachments(),
                    allowFileBacked = false,
                    staging = FileBackedSendStaging(),
                )
            assertTrue("stalled visual slot drops without hanging send", prepared.images.isEmpty())
            assertEquals(1, prepared.documents.attachments.size)
            release.countDown()
        }

    /** Removing a duplicate photo mid-commit rolls back only the removed copy and preserves the surviving lease. */
    @Test
    fun removingDuplicatePhotoDuringNativeCommitKeepsSurvivingLeaseIntact() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, controller, _, _ ->
            val groupId = controller.group.groupIdHex
            val fixture = buildInMemoryPhotoStagerFixture(context, app, groupId, LONG_TIMEOUT_MS)
            val photoUri = registerEntry("shared.png", "image/png", pngBytes())
            val slotOne = PendingMediaSlot("dup-1", photoUri)
            val slotTwo = PendingMediaSlot("dup-2", photoUri)

            val first =
                fixture.stager.stage(photoUri, slotOne.id, ACCOUNT, groupId, MediaQuality.Standard)
                    as PhotoDraftStageResult.Success
            val survivingLeaseId = first.photo.sourceLeaseId
            assertEquals(1, fixture.sources.lease(survivingLeaseId)?.references)

            val saveEntered = CompletableDeferred<Unit>()
            val releaseSave = CountDownLatch(1)
            val saveCount = AtomicInteger(0)
            fixture.gateway.beforeSave = {
                if (saveCount.incrementAndGet() == 1) {
                    saveEntered.complete(Unit)
                    releaseSave.awaitUninterruptibly(WAIT_SECONDS)
                }
            }

            val secondJob =
                launch {
                    fixture.stager.stage(
                        photoUri,
                        slotTwo.id,
                        ACCOUNT,
                        groupId,
                        MediaQuality.Standard,
                        onLockedResult = { result ->
                            if (result is PhotoDraftStageResult.Success) {
                                val photo = result.photo
                                fixture.removals.acceptPrepared(
                                    ACCOUNT,
                                    slotTwo.id,
                                    photo.attachment.id,
                                    photo.restoredFromNative,
                                    photo.sourceLeaseId,
                                )
                            }
                        },
                    )
                }
            saveEntered.await()

            secondJob.cancel()
            fixture.removals.remove(ACCOUNT, slotTwo, backed = null, prepared = null, isPreparing = true)
            releaseSave.countDown()
            secondJob.join()
            app.awaitMutations()

            assertEquals(1, fixture.sources.lease(survivingLeaseId)?.references)
            assertNotNull(fixture.sources.bytes(survivingLeaseId))
            val persistedIds =
                fixture.gateway.current
                    ?.mediaAttachments
                    ?.map { it.id }
            assertEquals(listOf(first.photo.attachment.id), persistedIds)
        }

    /** Cancelling a file-backed document read cleans up the late temporary snapshot file created after unblock. */
    @Test
    fun fileBackedRemovedDocumentDeletesLateStagedSnapshotFile() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, _, _ ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val finished = CompletableDeferred<Unit>()
            val payload = ByteArray(256) { 0x42 }
            val stalledUri =
                registerEntry("file-backed.bin", "application/octet-stream", payload, entered, release, finished)
            val reader =
                ConversationAttachmentReader(
                    appState = app,
                    context = context,
                    fileBackedLimits = { FileBackedSendLimits(perFileBytes = 4_096L, batchCiphertextBytes = 8_192L) },
                    usableSpace = { 64L * 1024L * 1024L },
                    providerReadTimeoutMs = LONG_TIMEOUT_MS,
                )

            val job =
                launch {
                    reader.readPickedDocuments(
                        uris = listOf(stalledUri),
                        bytesBudget = 4L,
                        allowFileBacked = true,
                    )
                }
            entered.await()
            job.cancelAndJoin()

            release.countDown()
            finished.await()
            assertTrue(
                "abandoned file-backed snapshot must be deleted",
                awaitCondition { stagedUploadFiles().isEmpty() },
            )
        }

    /** Restoring a file-backed draft never holds preparationMutex across or hangs on a stalled matched URI. */
    @Test
    fun draftRestoreDoesNotHoldPreparationMutexOrHangOnStalledUri() =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val group = conversationTimelineTestGroup().copy(groupIdHex = "c".repeat(64))
            val native = FileBackedDraftNative("caption")
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val stalledUri =
                registerEntry("restored.bin", "application/octet-stream", byteArrayOf(9, 8), entered, release)
            val attachmentId = stagedDocumentAttachmentId(ACCOUNT, group.groupIdHex, stalledUri.toString())
            native.holdFile(attachmentId, 2uL, byteArrayOf(9, 8))
            val gateway = MarmotMessageDraftGateway({ native.marmot })
            val repository = MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), dispatcher)
            val app =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(NoOpDraftPersistence),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = ACCOUNT,
                    messageDraftRepository = repository,
                )
            val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
            val owner =
                ConversationMediaDraftState(
                    app,
                    controller,
                    context,
                    backgroundScope,
                    PhotoEditorMessages("", "", "", ""),
                    providerReadTimeoutMs = SHORT_TIMEOUT_MS,
                    providerFirstByteTimeoutMs = SHORT_TIMEOUT_MS,
                )
            try {
                val ids = mapOf(stalledUri.toString() to attachmentId)
                owner.updateInputs(emptyList(), listOf(stalledUri), ACCOUNT, ids)
                val mutexAcquiredDuringProbe = AtomicBoolean(false)
                val restoreJob = launch { owner.restorePersistedAttachments() }
                entered.await()
                owner.preparationMutex.withLock { mutexAcquiredDuringProbe.set(true) }
                restoreJob.join()
                assertTrue("preparationMutex must stay free during provider probe", mutexAcquiredDuringProbe.get())
                release.countDown()
            } finally {
                controller.onCleared()
                withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
                Dispatchers.resetMain()
            }
        }

    /** Restoring a journaled collection times out a stalled readable probe and marks that item unrecoverable. */
    @Test
    fun collectionRestoreMarksStalledUriUnrecoverableWithoutHanging() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, _ ->
            val groupId = controller.group.groupIdHex
            val journal = AttachmentCollectionJournal(context.noBackupFilesDir)
            val planned =
                listOf(
                    PlannedCollectionItem("c0", CollectionItemKind.DOCUMENT, 16L * 1024L * 1024L),
                    PlannedCollectionItem("c1", CollectionItemKind.DOCUMENT, 20L * 1024L * 1024L),
                )
            val now = System.currentTimeMillis()
            val base =
                AttachmentCollectionOperation(
                    id = "stalled-restore-op",
                    accountRef = ACCOUNT,
                    groupIdHex = groupId,
                    items = planned.map { CollectionItem(it.id, "content://stalled/${it.id}", it.kind) },
                    chunks = planAttachmentChunks("stalled-restore-op", planned),
                    createdAtMs = now,
                    updatedAtMs = now,
                )
            val recorded =
                base.copy(
                    chunks =
                        base.chunks.mapIndexed { idx, chunk ->
                            chunk.copy(clientToken = "tok-$idx", state = CollectionChunkState.UPLOADING)
                        },
                    updatedAtMs = now,
                )
            journal.write(recorded)
            val stalledLatch = CountDownLatch(1)
            try {
                app.restoreCollectionOperations(
                    ACCOUNT,
                    groupId,
                    readable = { uri ->
                        if (uri.endsWith("c1")) stalledLatch.awaitUninterruptibly(WAIT_SECONDS)
                        true
                    },
                    tokenStatus = { token ->
                        if (token == "tok-0") CollectionTokenStatus.ACCEPTED else CollectionTokenStatus.NOT_ACCEPTED
                    },
                    providerReadTimeoutMs = SHORT_TIMEOUT_MS,
                )
                val restored = requireNotNull(app.attachmentCollections.operations.value["stalled-restore-op"])
                assertEquals(setOf("c1"), restored.unrecoverableItemIds)
            } finally {
                stalledLatch.countDown()
                journal.deleteConversation(ACCOUNT, groupId)
            }
        }

    /** Builds one isolated app, controller, gateway, and draft state with an injectable provider timeout. */
    private fun withHarness(
        timeoutMs: Long,
        block: suspend TestScope.(
            WhiteNoiseAppState,
            ConversationController,
            InMemoryMessageDraftGateway,
            ConversationMediaDraftState,
        ) -> Unit,
    ) = runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val gateway = InMemoryMessageDraftGateway()
        val repository = MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), dispatcher)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = ACCOUNT,
                messageDraftRepository = repository,
            )
        val group = conversationTimelineTestGroup().copy(groupIdHex = "a".repeat(64))
        val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
        val owner =
            ConversationMediaDraftState(
                app,
                controller,
                context,
                backgroundScope,
                PhotoEditorMessages("", "", "", ""),
                providerReadTimeoutMs = timeoutMs,
                providerFirstByteTimeoutMs = timeoutMs,
            )
        try {
            block(app, controller, gateway, owner)
        } finally {
            controller.onCleared()
            withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
            Dispatchers.resetMain()
        }
    }

    /** Registers one test file in [StallablePickProvider] with optional blocking latches and delays. */
    @Suppress("LongParameterList") // Test fixture helper wiring file metadata and optional stall controls.
    private fun registerEntry(
        name: String,
        mediaType: String,
        bytes: ByteArray,
        entered: CompletableDeferred<Unit>? = null,
        release: CountDownLatch? = null,
        finished: CompletableDeferred<Unit>? = null,
        stallOnGetType: Boolean = false,
        stallOnQuery: Boolean = false,
        openDelayMs: Long = 0L,
    ): Uri {
        val file = File(context.cacheDir, "reg-${fileSeq++}-$name").apply { writeBytes(bytes) }
        tempFiles += file
        StallablePickProvider.entries[name] =
            StallableEntry(file, mediaType, entered, release, finished, stallOnGetType, stallOnQuery, openDelayMs)
        return Uri.parse("content://$STALL_AUTHORITY/$name")
    }

    /** Produces valid minimal PNG bytes meeting the photo editor's minimum pixel dimension. */
    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** Lists any temporary upload snapshots still present in this process's upload_sources directory. */
    private fun stagedUploadFiles(): List<File> {
        val root = File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES)
        return root.walk().filter(File::isFile).toList()
    }

    /** Joins every currently active app mutation job launched by the draft owner. */
    private suspend fun WhiteNoiseAppState.awaitMutations() {
        requireNotNull(mutationsScope.coroutineContext[Job]).children.toList().joinAll()
    }

    private companion object {
        const val ACCOUNT = "account"
        const val SHORT_TIMEOUT_MS = 400L
        const val LONG_TIMEOUT_MS = 10_000L
        const val LARGE_BATCH_COUNT = 20
        const val HARNESS_TIMEOUT_SECONDS = 20L
    }
}

/** Real in-memory photo stager and visual removal coordinator for lease reference-count tests. */
private class InMemoryPhotoStagerFixture(
    sources: EditorSourceStore,
    gateway: InMemoryMessageDraftGateway,
    stager: PhotoDraftStager,
    removals: ConversationVisualDraftRemovals,
) {
    val sources: EditorSourceStore = sources
    val gateway: InMemoryMessageDraftGateway = gateway
    val stager: PhotoDraftStager = stager
    val removals: ConversationVisualDraftRemovals = removals
}

/** Builds an in-memory [PhotoDraftStager] backed by real [EditorSourceStore] lease accounting. */
private fun buildInMemoryPhotoStagerFixture(
    context: Context,
    app: WhiteNoiseAppState,
    groupId: String,
    timeoutMs: Long,
): InMemoryPhotoStagerFixture {
    val sources = EditorSourceStore(InMemoryEditorPayloads(), InMemoryEditorStrings())
    val sessions = EditorSessionStore(InMemoryEditorStrings())
    val gateway = InMemoryMessageDraftGateway()
    val drafts = MessageDraftRepository(gateway, sessions, Dispatchers.IO)
    val renderer = PhotoEditorRenderer(renderDispatcher = Dispatchers.IO, memoryBudgetBytes = { Long.MAX_VALUE })
    val mutex = Mutex()
    val stager =
        PhotoDraftStager(
            contentResolver = context.contentResolver,
            sources = sources,
            sessions = sessions,
            renderer = renderer,
            drafts = drafts,
            ioDispatcher = Dispatchers.IO,
            providerReadTimeoutMs = timeoutMs,
            commitMutex = mutex,
        )
    return InMemoryPhotoStagerFixture(
        sources = sources,
        gateway = gateway,
        stager = stager,
        removals = ConversationVisualDraftRemovals(app, groupId, stager, mutex),
    )
}
