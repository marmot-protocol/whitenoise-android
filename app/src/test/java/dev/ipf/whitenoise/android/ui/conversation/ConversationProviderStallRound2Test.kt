package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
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
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickFailure
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.StagedPreviewItem
import dev.ipf.whitenoise.android.ui.conversation.media.loadBoundedPreviewMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.trackingProviderRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Regression tests for lane/authority isolation, streaming heartbeats, partial cleanup, and collection refusal. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationProviderStallRound2Test {
    private var fileSeq = 0
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tempFiles = mutableListOf<File>()

    /** Registers [StallablePickProvider] on both stalled and healthy authorities and cleans temporary upload files. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
        Robolectric.setupContentProvider(StallablePickProvider::class.java, HEALTHY_AUTHORITY)
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Releases latches and deletes test temp files. */
    @After
    fun tearDown() {
        StallablePickProvider.releaseAll()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Collection preparation flags provider timeouts directly so refusal handling never reopens a wedged provider. */
    @Test
    fun collectionPreparationFlagsTimeoutAndSkipsWithoutHangingHealthySibling() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, _ ->
            val release = CountDownLatch(1)
            val stalledDoc =
                registerEntry("col-stalled.bin", "application/octet-stream", byteArrayOf(1), release = release)
            val healthyDoc = registerEntry("col-healthy.txt", "text/plain", "ok-sibling".toByteArray())
            val sender =
                ConversationMediaSender(
                    app,
                    controller,
                    context,
                    fileBackedLimits = { null },
                    providerReadTimeoutMs = SHORT_TIMEOUT_MS,
                ) {}
            val patientSender =
                ConversationMediaSender(
                    app,
                    controller,
                    context,
                    fileBackedLimits = { null },
                    providerReadTimeoutMs = LONG_TIMEOUT_MS,
                ) {}

            val preparedStalled =
                sender.prepareStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(stalledDoc),
                    preparedImageAttachments = emptyMap(),
                    preparedDocumentAttachments = emptyMap(),
                    allowFileBacked = true,
                    staging = FileBackedSendStaging(),
                )
            val preparedHealthy =
                patientSender.prepareStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(healthyDoc),
                    preparedImageAttachments = emptyMap(),
                    preparedDocumentAttachments = emptyMap(),
                    allowFileBacked = true,
                    staging = FileBackedSendStaging(),
                )

            assertTrue("timed-out document must report providerTimedOut", preparedStalled.providerTimedOut)
            assertTrue(preparedStalled.documents.attachments.isEmpty())
            assertFalse(isCollectionUriUnreadableBounded(context, stalledDoc.toString(), SHORT_TIMEOUT_MS))
            assertEquals(1, preparedHealthy.documents.attachments.size)
            release.countDown()
        }

    /** Saturating one authority caps only that authority; healthy authorities succeed and restore stays retryable. */
    @Test
    fun authorityQuotaIsolatesWedgedAuthorityAndKeepsSaturatedRestoreRetryable() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, _ ->
            val wedgedAuthority = "wedged-${fileSeq++}.test"
            val healthyAuthority = "healthy-${fileSeq++}.test"
            val release = CountDownLatch(1)
            val entered = List(4) { CompletableDeferred<Unit>() }
            val blockers =
                entered.map { gate ->
                    async {
                        runBoundedProviderRead(timeoutMs = LONG_TIMEOUT_MS, authority = wedgedAuthority) {
                            gate.complete(Unit)
                            release.awaitUninterruptibly(WAIT_SECONDS)
                            Unit
                        }
                    }
                }
            entered.awaitAll()

            val fifthSame =
                runBoundedProviderRead(timeoutMs = SHORT_TIMEOUT_MS, authority = wedgedAuthority) { "late" }
            val healthyRead =
                runBoundedProviderRead(timeoutMs = LONG_TIMEOUT_MS, authority = healthyAuthority) { "ok" }
            assertEquals(ProviderReadResult.Saturated, fifthSame)
            assertEquals(ProviderReadResult.Completed("ok"), healthyRead)

            val groupId = controller.group.groupIdHex
            val journal = AttachmentCollectionJournal(context.noBackupFilesDir)
            journal.write(seedSaturatedOperation(groupId, wedgedAuthority))
            try {
                app.restoreCollectionOperations(
                    ACCOUNT,
                    groupId,
                    readable = { true },
                    providerReadTimeoutMs = SHORT_TIMEOUT_MS,
                ) { token ->
                    if (token == "sat-0") CollectionTokenStatus.ACCEPTED else CollectionTokenStatus.NOT_ACCEPTED
                }
                val restored = requireNotNull(app.attachmentCollections.operations.value["saturated-restore-op"])
                assertTrue("saturated items must remain retryable", restored.unrecoverableItemIds.isEmpty())
            } finally {
                release.countDown()
                blockers.forEach { it.cancel() }
                journal.deleteConversation(ACCOUNT, groupId)
            }
        }

    /** Builds one two-chunk collection operation whose URIs point at [authority] for saturation restore tests. */
    private fun seedSaturatedOperation(
        groupId: String,
        authority: String,
    ): AttachmentCollectionOperation {
        val planned =
            listOf(
                PlannedCollectionItem("s0", CollectionItemKind.DOCUMENT, 16L * 1024L * 1024L),
                PlannedCollectionItem("s1", CollectionItemKind.DOCUMENT, 20L * 1024L * 1024L),
            )
        val now = System.currentTimeMillis()
        val base =
            AttachmentCollectionOperation(
                id = "saturated-restore-op",
                accountRef = ACCOUNT,
                groupIdHex = groupId,
                items = planned.map { CollectionItem(it.id, "content://$authority/${it.id}", it.kind) },
                chunks = planAttachmentChunks("saturated-restore-op", planned),
                createdAtMs = now,
                updatedAtMs = now,
            )
        return base.copy(
            chunks =
                base.chunks.mapIndexed { idx, chunk ->
                    chunk.copy(clientToken = "sat-$idx", state = CollectionChunkState.UPLOADING)
                },
        )
    }

    /** Stalling all 4 photo-lane permits does not starve document preparation on its independent permit pool. */
    @Test
    fun stalledPhotoLaneDoesNotStarveHealthyDocumentLane() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { _, _, _, owner ->
            val release = CountDownLatch(1)
            val entered = List(4) { CompletableDeferred<Unit>() }
            val stalledSlots =
                entered.mapIndexed { index, gate ->
                    val uri = registerEntry("stalled-lane-$index.png", "image/png", byteArrayOf(1), gate, release)
                    PendingMediaSlot("lane-photo-$index", uri)
                }
            val healthyDoc =
                registerEntry(
                    "lane-doc.txt",
                    "text/plain",
                    "independent-lane".toByteArray(),
                    authority = HEALTHY_AUTHORITY,
                )

            owner.updateInputs(stalledSlots, listOf(healthyDoc), ACCOUNT)
            owner.restorePersistedAttachments()
            owner.prepareMissingAttachments()
            entered.awaitAll()

            assertTrue(
                "document lane must prepare even while all 4 photo permits are stalled",
                awaitCondition {
                    testScheduler.runCurrent()
                    owner.preparedDocumentAttachments().containsKey(healthyDoc)
                },
            )
            owner.updateInputs(emptyList(), emptyList(), ACCOUNT)
            release.countDown()
        }

    /** Steady bytes keep a stream alive although all its pauses together last longer than one idle limit. */
    @Test
    fun continuousByteProgressExtendsIdleWatchdogOnInMemoryStream() =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val totalChunks = 20
            val read =
                runBoundedProviderRead(timeoutMs = 1_500L, maxTotalMs = 15_000L) { handle ->
                    val chunked =
                        object : InputStream() {
                            private var remaining = totalChunks

                            override fun read(): Int = -1

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int {
                                if (remaining <= 0) return -1
                                remaining -= 1
                                Thread.sleep(100L)
                                b[off] = 0x2A
                                return 1
                            }
                        }
                    chunked.trackingProviderRead(handle).use { it.readBytes() }
                }
            assertTrue("progressing stream must complete rather than time out", read is ProviderReadResult.Completed)
            assertEquals(totalChunks, (read as ProviderReadResult.Completed).value.size)
        }

    /** A partial temp file created mid-copy is deleted on timeout BEFORE the blocked provider unblocks. */
    @Test
    fun midCopyBlockedStagedDocumentDeletesPartialFileBeforeProviderUnblocks() =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val dir = File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).apply { mkdirs() }
            val release = CountDownLatch(1)
            val wroteFirstChunk = CompletableDeferred<Unit>()
            val result =
                runBoundedProviderRead(timeoutMs = PATIENT_TIMEOUT_MS) { handle ->
                    val blockingStream =
                        object : InputStream() {
                            private val calls = AtomicInteger(0)

                            override fun read(): Int = -1

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int =
                                if (calls.incrementAndGet() == 1) {
                                    b[off] = 0x55
                                    wroteFirstChunk.complete(Unit)
                                    1
                                } else {
                                    release.awaitUninterruptibly(HARNESS_TIMEOUT_SECONDS)
                                    -1
                                }
                        }
                    readStagedDocument(dir, 1024L, handle.progressCheck()) { blockingStream }
                }
            wroteFirstChunk.await()
            assertEquals(ProviderReadResult.TimedOut, result)
            assertTrue(
                "partial temp file must be deleted before the wedged provider returns",
                awaitCondition {
                    val remaining = dir.walk().filter(File::isFile).toList()
                    remaining.isEmpty()
                },
            )
            release.countDown()
        }

    /** Bounded preview metadata resolves healthy siblings promptly even when another item is stalled. */
    @Test
    fun boundedPreviewMetadataResolvesHealthySiblingAlongsideStalledItem() =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val release = CountDownLatch(1)
            val stalledUri =
                registerEntry(
                    "meta-stalled.txt",
                    "text/plain",
                    "slow".toByteArray(),
                    release = release,
                    stallOnGetType = true,
                )
            val healthyUri = registerEntry("meta-healthy.txt", "text/plain", "fast".toByteArray())
            val metadata =
                loadBoundedPreviewMetadata(
                    context,
                    listOf(StagedPreviewItem.Document(stalledUri), StagedPreviewItem.Document(healthyUri)),
                    providerReadTimeoutMs = PATIENT_TIMEOUT_MS,
                )
            assertEquals("meta-healthy.txt", metadata[healthyUri]?.displayName)
            assertNotNull(metadata[stalledUri])
            release.countDown()
        }

    /** `FileBackedPickBudget.forkForWorker` preserves staging reservations and refused `admit` leaves budget clean. */
    @Test
    fun fileBackedBudgetForkPreservesStagingReservationAndRefusalDoesNotMutateBudget() {
        val dir = File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).apply { mkdirs() }
        val parentStaging = FileBackedSendStaging().apply { reserve(4_096L) }
        val budget =
            FileBackedPickBudget(
                directory = dir,
                limits = FileBackedSendLimits(perFileBytes = 100L, batchCiphertextBytes = 128L),
                usableBytes = { 64L * 1024L * 1024L },
                staging = parentStaging,
            )
        val workerStaging = FileBackedSendStaging()
        budget.forkForWorker(workerStaging)
        assertEquals(4_096L, workerStaging.largestUploadWriteBytes)
        assertEquals(FileBackedPickFailure.TOO_LARGE, budget.admit(byteCount = 500L, inMemory = false))
        assertEquals(4_096L, parentStaging.largestUploadWriteBytes)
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
        val group = conversationTimelineTestGroup().copy(groupIdHex = "d".repeat(64))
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

    /** Registers one test file in [StallablePickProvider] with optional stall latches. */
    @Suppress("LongParameterList") // Test fixture helper wiring file metadata and optional stall controls.
    private fun registerEntry(
        name: String,
        mediaType: String,
        bytes: ByteArray,
        entered: CompletableDeferred<Unit>? = null,
        release: CountDownLatch? = null,
        stallOnGetType: Boolean = false,
        authority: String = STALL_AUTHORITY,
    ): Uri {
        val file = File(context.cacheDir, "r2-${fileSeq++}-$name").apply { writeBytes(bytes) }
        tempFiles += file
        StallablePickProvider.entries[name] =
            StallableEntry(file, mediaType, entered, release, stallOnGetType = stallOnGetType)
        return Uri.parse("content://$authority/$name")
    }

    private companion object {
        const val ACCOUNT = "account"
        const val HEALTHY_AUTHORITY = "dev.ipf.whitenoise.test.healthypicks"
        const val SHORT_TIMEOUT_MS = 350L
        const val LONG_TIMEOUT_MS = 10_000L
        const val HARNESS_TIMEOUT_SECONDS = 20L
    }
}
