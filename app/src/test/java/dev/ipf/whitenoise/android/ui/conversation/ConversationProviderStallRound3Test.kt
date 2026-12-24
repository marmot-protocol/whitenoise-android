package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.StagedPreviewItem
import dev.ipf.whitenoise.android.ui.conversation.media.loadBoundedPreviewMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Regression tests for same-authority queueing, heap budgeting, retryable saturation, and stream-close cleanup. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationProviderStallRound3Test {
    private var fileSeq = 0
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tempFiles = mutableListOf<File>()

    /** Registers [StallablePickProvider] and cleans temporary upload files. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Releases latches and deletes temporary files. */
    @After
    fun tearDown() {
        StallablePickProvider.releaseAll()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Overlapping healthy photos, docs, and metadata on ONE authority queue cleanly with zero false Saturation. */
    @Test
    fun concurrentHealthySameAuthorityPrepAndMetadataNeverFailsOrSaturates() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, _, owner ->
            val png = pngBytes()
            val photoSlots =
                (0 until 6).map { index ->
                    val uri = registerEntry("same-p-$index.png", "image/png", png, openDelayMs = 15L)
                    PendingMediaSlot("same-slot-$index", uri)
                }
            val docUris =
                (0 until 6).map { index ->
                    registerEntry("same-d-$index.txt", "text/plain", "doc-$index".toByteArray(), openDelayMs = 15L)
                }
            val previewItems =
                photoSlots.map(StagedPreviewItem::Media) + docUris.map(StagedPreviewItem::Document)

            owner.updateInputs(photoSlots, docUris, ACCOUNT)
            owner.restorePersistedAttachments()
            val metadataJob = async { loadBoundedPreviewMetadata(context, previewItems, LONG_TIMEOUT_MS) }
            owner.prepareMissingAttachments()
            val metadata = metadataJob.await()
            app.awaitMutations()

            assertFalse(owner.isPreparing)
            assertNull("healthy same-authority overlap must not raise a notice", app.transientNotice)
            assertEquals(6, owner.preparedAttachments().size)
            assertEquals(6, owner.preparedDocumentAttachments().size)
            docUris.forEachIndexed { index, uri ->
                assertEquals("same-d-$index.txt", metadata[uri]?.displayName)
            }
        }

    /** Four wedged threads on one authority trigger fast Saturation while healthy authorities still succeed. */
    @Test
    fun wedgedAuthorityFailsFastWithSaturatedWhileHealthyAuthoritySucceeds() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { _, _, _, _ ->
            val wedgedAuth = "wedged-r3-${fileSeq++}.test"
            val healthyAuth = "healthy-r3-${fileSeq++}.test"
            val release = CountDownLatch(1)
            try {
                val abandoned =
                    List(4) {
                        async {
                            runBoundedProviderRead(timeoutMs = PATIENT_TIMEOUT_MS, authority = wedgedAuth) {
                                release.awaitUninterruptibly(WAIT_SECONDS)
                                Unit
                            }
                        }
                    }.awaitAll()
                assertTrue(abandoned.all { it == ProviderReadResult.TimedOut })

                // A queued fifth read would get a slot when the wedged calls end, well before its own limit.
                val fifth = runBoundedProviderRead(timeoutMs = LONG_TIMEOUT_MS, authority = wedgedAuth) { "late" }
                assertEquals("a wedged authority must fail fast", ProviderReadResult.Saturated, fifth)
                assertEquals(
                    ProviderReadResult.Completed("ok"),
                    runBoundedProviderRead(timeoutMs = LONG_TIMEOUT_MS, authority = healthyAuth) { "ok" },
                )
            } finally {
                release.countDown()
            }
        }

    /** A collection chunk hitting a saturated authority transitions to retryable FAILED instead of SKIPPED. */
    @Test
    fun saturatedCollectionChunkFailsRetryablyInsteadOfSkipping() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, _ ->
            val wedgedAuth = "sat-col-${fileSeq++}.test"
            val release = CountDownLatch(1)
            val abandoned =
                List(4) {
                    async {
                        runBoundedProviderRead(timeoutMs = PATIENT_TIMEOUT_MS, authority = wedgedAuth) {
                            release.awaitUninterruptibly(HARNESS_TIMEOUT_SECONDS)
                            Unit
                        }
                    }
                }.awaitAll()
            assertTrue(abandoned.all { it == ProviderReadResult.TimedOut })

            val sender =
                ConversationMediaSender(
                    app,
                    controller,
                    context,
                    fileBackedLimits = { null },
                    providerReadTimeoutMs = SHORT_TIMEOUT_MS,
                ) {}
            val satUri = Uri.parse("content://$wedgedAuth/doc.txt")
            val prepared =
                sender.prepareStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(satUri),
                    preparedImageAttachments = emptyMap(),
                    preparedDocumentAttachments = emptyMap(),
                    allowFileBacked = true,
                    staging = FileBackedSendStaging(),
                )
            assertTrue("saturated read must set providerSaturated", prepared.providerSaturated)
            assertFalse("saturated read must not masquerade as providerTimedOut", prepared.providerTimedOut)

            val groupId = controller.group.groupIdHex
            val op = startSingleItemCollectionOp(app, groupId, satUri)
            val driveJob =
                launch {
                    val run = CollectionRun(op.id, ACCOUNT, groupId, app.mediaUploadSessionEpoch(), null)
                    AttachmentCollectionSender { sender }.drive(run, lease = null)
                }
            try {
                val live =
                    app.attachmentCollections.operations
                        .first { ops -> ops[op.id]?.chunks?.firstOrNull()?.state == CollectionChunkState.FAILED }
                        .getValue(op.id)
                assertEquals(CollectionChunkState.FAILED, live.chunks.first().state)
                assertNotEquals(CollectionItemState.SKIPPED, live.items.first().state)
            } finally {
                driveJob.cancelAndJoin()
                app.attachmentCollections.discard(op.id)
                release.countDown()
            }
        }

    /** Admits and starts a single-document collection operation pointing at [uri]. */
    private suspend fun startSingleItemCollectionOp(
        app: WhiteNoiseAppState,
        groupId: String,
        uri: Uri,
    ): AttachmentCollectionOperation {
        val planned = listOf(PlannedCollectionItem("sat-item", CollectionItemKind.DOCUMENT, 10L))
        val now = System.currentTimeMillis()
        val op =
            AttachmentCollectionOperation(
                id = "sat-chunk-op",
                accountRef = ACCOUNT,
                groupIdHex = groupId,
                items = listOf(CollectionItem("sat-item", uri.toString(), CollectionItemKind.DOCUMENT)),
                chunks = planAttachmentChunks("sat-chunk-op", planned),
                createdAtMs = now,
                updatedAtMs = now,
            )
        val admission = app.attachmentCollections.admissions.begin(ACCOUNT, groupId)
        val admitted = app.attachmentCollections.start(op, admission) { true }
        app.attachmentCollections.admissions.release(admission)
        assertTrue(admitted)
        return op
    }

    /** Pending-commit byte budget pauses extra reads behind a stalled head item until committed or cancelled. */
    @Test
    fun pendingCommitByteBudgetBoundsUncommittedReadsBehindStalledHead() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, _, _ ->
            val tracker = DraftPreparationTracker(app, {}, maxPendingCommitBytes = 1_000L)
            val headEntered = CompletableDeferred<Unit>()
            val releaseHead = CompletableDeferred<Unit>()
            val readsStarted = AtomicInteger(0)
            val commits = mutableListOf<Int>()

            tracker.launch("item-0", isDocument = true) { prep ->
                var held: CommitByteReservation? = null
                try {
                    prep.withBoundedRead { reservation ->
                        held = reservation
                        readsStarted.incrementAndGet()
                        headEntered.complete(Unit)
                        releaseHead.await()
                    }
                    prep.awaitCommitTurn()
                    commits += 0
                } finally {
                    held?.release()
                }
            }
            headEntered.await()

            for (index in 1..5) {
                tracker.launch("item-$index", isDocument = true) { prep ->
                    var held: CommitByteReservation? = null
                    try {
                        prep.withBoundedRead { reservation ->
                            held = reservation
                            readsStarted.incrementAndGet()
                        }
                        held?.update(600L)
                        prep.awaitCommitTurn()
                        commits += index
                    } finally {
                        held?.release()
                    }
                }
            }
            testScheduler.runCurrent()
            assertTrue("reads behind stalled head must pause once budget fills", readsStarted.get() <= 3)

            releaseHead.complete(Unit)
            app.awaitMutations()
            assertEquals(listOf(0, 1, 2, 3, 4, 5), commits)
        }

    /** A timed-out visual read skips the secondary `safeGetType` lookup instead of paying a second provider stall. */
    @Test
    fun timedOutVisualReadSkipsSecondarySafeGetTypeLookup() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, _ ->
            val release = CountDownLatch(1)
            val getTypeCalls = AtomicInteger(0)
            val uri =
                registerEntry(
                    "no-repeat-mime.mp4",
                    "video/mp4",
                    byteArrayOf(1, 2, 3),
                    release = release,
                    stallOnGetType = true,
                    getTypeCalls = getTypeCalls,
                )
            val sender =
                ConversationMediaSender(
                    app,
                    controller,
                    context,
                    fileBackedLimits = { null },
                    providerReadTimeoutMs = PATIENT_TIMEOUT_MS,
                ) {}

            val prepared =
                sender.prepareStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("no-repeat", uri)),
                    documentUris = emptyList(),
                    preparedImageAttachments = emptyMap(),
                    preparedDocumentAttachments = emptyMap(),
                    allowFileBacked = false,
                    staging = FileBackedSendStaging(),
                )
            assertTrue(prepared.providerTimedOut)
            assertEquals("must not re-query getType after visual timeout", 1, getTypeCalls.get())
            release.countDown()
        }

    /**
     * Stalled journaled collections share one restore deadline. The first one uses all of it, so no read of the second
     * may start; with a deadline of its own, the second collection would read as well.
     */
    @Test
    fun multipleStalledJournaledCollectionsShareOneAggregateRestoreDeadline() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, _ ->
            val groupId = controller.group.groupIdHex
            val journal = AttachmentCollectionJournal(context.noBackupFilesDir)
            val now = System.currentTimeMillis()
            listOf("agg-op-1", "agg-op-2").forEach { opId ->
                val planned =
                    listOf(
                        PlannedCollectionItem("$opId-a", CollectionItemKind.DOCUMENT, 16L * 1024L * 1024L),
                        PlannedCollectionItem("$opId-b", CollectionItemKind.DOCUMENT, 20L * 1024L * 1024L),
                    )
                val base =
                    AttachmentCollectionOperation(
                        id = opId,
                        accountRef = ACCOUNT,
                        groupIdHex = groupId,
                        items = planned.map { CollectionItem(it.id, "content://agg/$opId/${it.id}", it.kind) },
                        chunks = planAttachmentChunks(opId, planned),
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                journal.write(
                    base.copy(
                        chunks =
                            base.chunks.mapIndexed { idx, chunk ->
                                chunk.copy(clientToken = "$opId-tok-$idx", state = CollectionChunkState.UPLOADING)
                            },
                    ),
                )
            }
            val stallLatch = CountDownLatch(1)
            val collectionsRead = ConcurrentHashMap.newKeySet<String>()
            try {
                app.restoreCollectionOperations(
                    ACCOUNT,
                    groupId,
                    readable = { uri ->
                        collectionsRead += uri.removePrefix("content://agg/").substringBefore('/')
                        if (uri.endsWith("-b")) stallLatch.awaitUninterruptibly(WAIT_SECONDS)
                        true
                    },
                    providerReadTimeoutMs = SHARED_DEADLINE_MS,
                ) { token ->
                    if (token.endsWith("-0")) CollectionTokenStatus.ACCEPTED else CollectionTokenStatus.NOT_ACCEPTED
                }
                assertEquals("one deadline lets one collection read: $collectionsRead", 1, collectionsRead.size)
            } finally {
                stallLatch.countDown()
                journal.deleteConversation(ACCOUNT, groupId)
            }
        }

    /** A provider stream that stalls inside `close()` after EOF still deletes its temp file immediately on timeout. */
    @Test
    fun stalledInputStreamCloseStillDeletesPartialTempFileOnTimeout() =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val dir = File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).apply { mkdirs() }
            val closeEntered = CompletableDeferred<Unit>()
            val releaseClose = CountDownLatch(1)
            val result =
                runBoundedProviderRead(timeoutMs = PATIENT_TIMEOUT_MS) { handle ->
                    val stallingCloseStream =
                        object : InputStream() {
                            private var sent = false

                            override fun read(): Int = -1

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int =
                                if (!sent) {
                                    sent = true
                                    b[off] = 0x7A
                                    1
                                } else {
                                    -1
                                }

                            override fun close() {
                                closeEntered.complete(Unit)
                                releaseClose.awaitUninterruptibly(HARNESS_TIMEOUT_SECONDS)
                            }
                        }
                    readStagedDocument(dir, 1024L, handle.progressCheck()) { stallingCloseStream }
                }
            closeEntered.await()
            assertEquals(ProviderReadResult.TimedOut, result)
            assertTrue(
                "temp file must be deleted on timeout even while InputStream.close() is wedged",
                awaitCondition {
                    val remaining = dir.walk().filter(File::isFile).toList()
                    remaining.isEmpty()
                },
            )
            releaseClose.countDown()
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
        val group = conversationTimelineTestGroup().copy(groupIdHex = "e".repeat(64))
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

    /** Registers one test file in [StallablePickProvider] with optional delays, latches, and counters. */
    @Suppress("LongParameterList") // Test fixture helper wiring file metadata and optional stall controls.
    private fun registerEntry(
        name: String,
        mediaType: String,
        bytes: ByteArray,
        release: CountDownLatch? = null,
        stallOnGetType: Boolean = false,
        openDelayMs: Long = 0L,
        getTypeCalls: AtomicInteger? = null,
    ): Uri {
        val file = File(context.cacheDir, "r3-${fileSeq++}-$name").apply { writeBytes(bytes) }
        tempFiles += file
        StallablePickProvider.entries[name] =
            StallableEntry(
                file = file,
                mediaType = mediaType,
                release = release,
                stallOnGetType = stallOnGetType,
                openDelayMs = openDelayMs,
                getTypeCalls = getTypeCalls,
            )
        return Uri.parse("content://$STALL_AUTHORITY/$name")
    }

    /** Produces valid minimal PNG bytes for photo staging tests. */
    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** Joins every currently active app mutation job launched by the draft owner. */
    private suspend fun WhiteNoiseAppState.awaitMutations() {
        requireNotNull(mutationsScope.coroutineContext[Job]).children.toList().joinAll()
    }

    private companion object {
        const val ACCOUNT = "account"
        const val SHORT_TIMEOUT_MS = 350L
        const val LONG_TIMEOUT_MS = 10_000L

        /** Long enough for a slow machine to start the first read, and shorter than a [WAIT_SECONDS] stall. */
        const val SHARED_DEADLINE_MS = 2_000L
        const val HARNESS_TIMEOUT_SECONDS = 20L
    }
}
