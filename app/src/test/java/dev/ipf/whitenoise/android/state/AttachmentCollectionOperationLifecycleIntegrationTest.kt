package dev.ipf.whitenoise.android.state

import android.net.Uri
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionSender
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.collectionChunkKey
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.retryCollectionChunk
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.conversation.share.buildVCard
import dev.ipf.whitenoise.android.ui.conversation.share.parseSharedContactFromText
import dev.ipf.whitenoise.android.ui.conversation.skipCollectionChunk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/**
 * Drives collection sends (#2576) through the shipping composer sender and conversation controller, with
 * scripted upload and publish seams: chunking, caption placement, the journal, failures set aside, retries,
 * cancellation, account changes and restoration after the process ends.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionOperationLifecycleIntegrationTest {
    /** Records what each native call saw, in order. */
    private class Calls {
        val uploads: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
        val publishes: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    }

    /** A staged visual pick whose draft bytes are already prepared, so no decoder runs. */
    private fun image(index: Int) =
        PendingMediaSlot("slot-$index", Uri.parse("content://collection.test/image/$index")) to
            PendingAttachment(ByteArray(64) { index.toByte() }, "image/jpeg", "image-$index.jpg")

    /** A staged document whose draft bytes are already prepared. */
    private fun document(index: Int) =
        Uri.parse("content://collection.test/doc/$index") to
            PendingAttachment(ByteArray(64) { index.toByte() }, "application/pdf", "doc-$index.pdf")

    /** Runs [block] with Main on the test scheduler and the fixture cleaned up afterwards. */
    private fun lifecycle(
        uploadFailures: Set<Int> = emptySet(),
        publishFailures: Set<Int> = emptySet(),
        disappearingSecs: ULong = 0uL,
        onPublish: (WhiteNoiseAppState, Int) -> Unit = { _, _ -> },
        onUpload: (WhiteNoiseAppState) -> Unit = {},
        block: suspend TestScope.(Fixture) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val state = mediaSendReconciliationAppState()
        val calls = Calls()
        var uploadAttempts = 0
        var publishAttempts = 0
        val controller =
            collectionLifecycleController(
                state,
                disappearingSecs,
                upload = { request ->
                    uploadAttempts += 1
                    onUpload(state)
                    if (uploadAttempts in uploadFailures) error("scripted upload failure")
                    calls.uploads += request.attachments.map { it.fileName }
                },
                publish = { caption ->
                    publishAttempts += 1
                    onPublish(state, publishAttempts)
                    if (publishAttempts in publishFailures) error("scripted publish failure")
                    calls.publishes += caption
                },
            )
        try {
            controller.retryMembers()
            val sender = ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { null }) {}
            block(Fixture(state, controller, sender, calls))
        } finally {
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
    }

    /** Everything one test needs to drive and observe a send. */
    private class Fixture(
        val state: WhiteNoiseAppState,
        val controller: ConversationController,
        val sender: ConversationMediaSender,
        val calls: Calls,
    ) {
        val registry: AttachmentCollectionRegistry
            get() = state.attachmentCollections
        val operation: AttachmentCollectionOperation?
            get() =
                registry.operations.value.values
                    .singleOrNull()
        val journalFiles: List<File>
            get() =
                File(state.appContext.noBackupFilesDir, "attachment_collections")
                    .also { awaitAttachmentCollectionJournal() }
                    .walkTopDown()
                    .filter { it.isFile }
                    .toList()
    }

    /** Advances Main and the snapshot system until [condition] holds, with real time for IO hops. */
    private fun TestScope.awaitUntil(
        description: String,
        condition: () -> Boolean,
    ) {
        repeat(AWAIT_ROUNDS) {
            Snapshot.sendApplyNotifications()
            testScheduler.advanceUntilIdle()
            if (condition()) return
            Thread.sleep(AWAIT_SLEEP_MS)
        }
        fail("timed out waiting for $description")
    }

    /** Sends [images] and [documents] with [caption] through the composer's staged-send entry point. */
    private fun Fixture.send(
        images: List<Pair<PendingMediaSlot, PendingAttachment>>,
        documents: List<Pair<Uri, PendingAttachment>> = emptyList(),
        caption: String = "",
    ) {
        sender.sendStagedAttachments(
            imageSlots = images.map { it.first },
            documentUris = documents.map { it.first },
            caption = caption,
            preparedImageAttachments = images.associate { it.first.id to it.second },
            preparedDocumentAttachments = documents.associate { it.first to it.second },
        )
    }

    /** One hundred mixed items go out as ordered bounded chunks, with the trimmed caption on chunk 1 only. */
    @Test
    fun hundredMixedItemsSendAsOrderedChunksWithCaptionOnlyOnTheFirst() =
        lifecycle { fixture ->
            val images = List(90) { image(it) }
            val documents = List(10) { document(it) }
            fixture.send(images, documents, caption = "  holiday  ")
            awaitUntil("all chunks published") { fixture.calls.publishes.size == 19 }
            awaitUntil("operation finished") { fixture.operation == null }
            val uploaded = fixture.calls.uploads
            assertEquals(images.map { it.second.fileName } + documents.map { it.second.fileName }, uploaded.flatten())
            assertTrue(uploaded.all { it.size <= ATTACHMENT_CHUNK_MAX_ITEMS })
            assertEquals(listOf("holiday") + List(18) { null }, fixture.calls.publishes)
            assertTrue("terminal success deletes the journal", fixture.journalFiles.isEmpty())
        }

    /** The journal on disk holds each chunk's MDK token by the time that chunk's upload starts. */
    @Test
    fun chunkTokenIsJournaledBeforeItsUpload() {
        val journaledAtUpload = Collections.synchronizedList(mutableListOf<Boolean>())
        lifecycle(
            onUpload = { state ->
                val live =
                    state.attachmentCollections.operations.value.values
                        .single()
                val uploading = live.chunks.first { it.state == CollectionChunkState.UPLOADING }
                val onDisk =
                    AttachmentCollectionJournal(state.appContext.noBackupFilesDir)
                        .read(live.accountRef, live.groupIdHex)
                        .single()
                journaledAtUpload += onDisk.chunks.single { it.id == uploading.id }.clientToken == uploading.clientToken
            },
        ) { fixture ->
            fixture.send(List(12) { image(it) })
            awaitUntil("both chunks published") { fixture.calls.publishes.size == 2 }
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(listOf(true, true), journaledAtUpload)
            assertEquals(2, fixture.calls.publishes.size)
        }
    }

    /** A publish-only failure is set aside for the later chunk; Retry reuses the uploaded blobs and publishes once. */
    @Test
    fun publishOnlyFailureIsSetAsideAndRetryReusesTheUpload() =
        lifecycle(publishFailures = setOf(2)) { fixture ->
            fixture.send(images = emptyList(), documents = List(3) { document(it) })
            awaitUntil("only the failed chunk left") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            assertEquals(3, fixture.calls.uploads.size)
            assertEquals(2, fixture.calls.publishes.size)
            assertTrue("the record survives a failure", fixture.journalFiles.isNotEmpty())
            val operation = requireNotNull(fixture.operation)
            val blocked = operation.failedChunks.single()
            fixture.controller.retryCollectionChunk(operation.id, blocked.id)
            fixture.controller.retryCollectionChunk(operation.id, blocked.id)
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals("the failed chunk's upload is reused", 3, fixture.calls.uploads.size)
            assertEquals(listOf("doc-0.pdf", "doc-1.pdf", "doc-2.pdf"), fixture.calls.uploads.flatten())
            assertEquals(3, fixture.calls.publishes.size)
        }

    /** An upload failure retried by repeated taps uploads once more and publishes once. */
    @Test
    fun repeatedRetryTapsAfterUploadFailureNeverDuplicate() =
        lifecycle(uploadFailures = setOf(1)) { fixture ->
            fixture.send(images = emptyList(), documents = List(2) { document(it) })
            awaitUntil("only the failed chunk left") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            assertEquals("the chunk behind the failed one goes on", listOf(listOf("doc-1.pdf")), fixture.calls.uploads)
            val operation = requireNotNull(fixture.operation)
            val blocked = operation.failedChunks.single()
            val token = requireNotNull(blocked.clientToken)
            repeat(3) { fixture.controller.retryCollectionChunk(operation.id, blocked.id) }
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(listOf(listOf("doc-1.pdf"), listOf("doc-0.pdf")), fixture.calls.uploads)
            assertEquals(2, fixture.calls.publishes.size)
            assertTrue(
                "the retried chunk kept its token",
                fixture.controller.timeline.any { it.id == collectionChunkKey(token) },
            )
        }

    /** An evicted failed bubble relinquishes its token and the retry sends the original sources once. */
    @Test
    fun evictedFailedBubbleReplansOnlyItsUnsentChunk() =
        lifecycle(uploadFailures = setOf(2)) { fixture ->
            val picks = fixture.readableDocuments()
            fixture.send(images = emptyList(), documents = picks, caption = "First document")
            awaitUntil("second chunk blocked") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val token = requireNotNull(fixture.operation?.controlChunk?.clientToken)
            val key = collectionChunkKey(token)
            val failed = fixture.controller.optimisticMessages.getValue(key)
            assertEquals(MessageStatus.Failed, failed.status)
            assertTrue(fixture.controller.pendingAttachmentsList(token).isNotEmpty())
            fixture.controller.retainedMediaUploads.remove(key)
            fixture.controller.retryFailedSend(failed)
            fixture.controller.retryFailedSend(failed)
            awaitUntil("retry finished") { fixture.operation == null }
            assertFalse(fixture.controller.optimisticMessages.containsKey(key))
            assertEquals(picks.map { it.second.fileName }, fixture.calls.uploads.flatten())
            assertEquals(2, fixture.calls.publishes.size)
            assertEquals(1, fixture.calls.publishes.count { it == "First document" })
        }

    /** Retry on an evicted, paused collection reports where the send stopped and leaves the file waiting for Resume. */
    @Test
    fun evictedPausedCollectionRetryReportsInterruptedProgress() =
        lifecycle(uploadFailures = setOf(2)) { fixture ->
            fixture.send(images = emptyList(), documents = fixture.readableDocuments())
            awaitUntil("second chunk blocked") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val operation = requireNotNull(fixture.operation)
            val token = requireNotNull(operation.failedChunks.single().clientToken)
            val key = collectionChunkKey(token)
            val failed = fixture.controller.optimisticMessages.getValue(key)
            fixture.registry.update(operation.id) { it.copy(paused = true) }
            fixture.controller.retainedMediaUploads.remove(key)
            fixture.controller.retryFailedSend(failed)
            val notice = requireNotNull(fixture.state.transientNotice)
            assertEquals(AppText.Resource(R.string.attachment_collection_paused, listOf(1, 2)), notice.title)
            assertTrue(notice.isForConversation(operation.accountRef, operation.groupIdHex))
            assertEquals(CollectionChunkState.PLANNED, fixture.operation?.unsentChunk(token)?.state)
            assertEquals(CollectionOperationPhase.PAUSED, fixture.operation?.phase)
            assertEquals(MessageStatus.Failed, fixture.controller.optimisticMessages[key]?.status)
            assertEquals(1, fixture.calls.publishes.size)
        }

    /** A hidden native draft-cleanup record must not take over Retry for a standalone photo. */
    @Test
    fun evictedStandalonePhotoWithCleanupRecordStillAsksToReattach() =
        lifecycle(uploadFailures = setOf(1)) { fixture ->
            val photo = image(0).second
            fixture.controller.sendAttachments(listOf(photo), caption = null)
            val failed =
                fixture.controller.optimisticMessages.values
                    .single()
            assertEquals(MessageStatus.Failed, failed.status)
            val token = failed.record.messageIdHex
            val now = fixture.registry.now()
            val item = CollectionItem("photo", "", CollectionItemKind.DOCUMENT, CollectionItemState.UPLOADING)
            val chunk = CollectionChunk(token, 0, listOf(item.id), false, token, CollectionChunkState.UPLOADING)
            val cleanup =
                AttachmentCollectionOperation(
                    id = "stored-$token",
                    accountRef = requireNotNull(fixture.controller.boundAccountRef),
                    groupIdHex = fixture.controller.group.groupIdHex,
                    items = listOf(item),
                    chunks = listOf(chunk),
                    createdAtMs = now,
                    updatedAtMs = now,
                    paused = true,
                    cleanupOnly = true,
                )
            assertTrue(fixture.registry.start(cleanup))
            fixture.controller.retainedMediaUploads.remove(failed.id)
            fixture.state.clearToast()
            fixture.controller.retryFailedSend(failed)
            assertEquals(AppText.Resource(R.string.toast_reattach_to_retry_media), fixture.state.toast?.title)
            assertEquals(cleanup, fixture.operation)
            assertEquals(MessageStatus.Failed, fixture.controller.optimisticMessages[failed.id]?.status)
            assertTrue(fixture.calls.publishes.isEmpty())
        }

    /** The panel retries from the original sources, naming an unavailable item without blocking later items. */
    @Test
    fun panelRetryPromptsToReselectAnUnreadableSource() =
        lifecycle(uploadFailures = setOf(1)) { fixture ->
            val picks = fixture.readableDocuments()
            fixture.send(images = emptyList(), documents = picks, caption = "Caption survives")
            awaitUntil("first chunk blocked") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val operation = requireNotNull(fixture.operation)
            val failed = operation.failedChunks.single()
            assertNull("the caption moved on, and the failed message that held it was withdrawn", failed.clientToken)
            assertFalse(fixture.controller.timeline.any { it.status == MessageStatus.Failed })
            assertTrue(File(requireNotNull(picks.first().first.path)).delete())
            fixture.controller.retryCollectionChunk(operation.id, failed.id)
            awaitUntil("retry finished") { fixture.operation == null }
            assertEquals(listOf(listOf(picks.last().second.fileName)), fixture.calls.uploads)
            assertEquals(listOf("Caption survives"), fixture.calls.publishes)
            assertEquals(AppText.Resource(R.string.attachment_collection_reselect), fixture.state.toast?.detail)
        }

    /** Real readable file URIs give a replan an independent source after the prepared bytes are released. */
    private fun Fixture.readableDocuments(): List<Pair<Uri, PendingAttachment>> =
        List(2) { index ->
            val file = File(state.appContext.cacheDir, "retry-collection-$index.txt")
            file.writeText("document $index")
            Uri.fromFile(file) to PendingAttachment(file.readBytes(), "text/plain", file.name)
        }

    /** A token that could not be written is withdrawn before upload and the panel can retry after repair. */
    @Test
    fun panelRetriesAfterFailedTokenWriteWithNoBubble() =
        afterFailedTokenWrite { fixture, operation, blockedWrite, attachment ->
            val failed = requireNotNull(fixture.operation?.failedChunks?.single())
            assertTrue(blockedWrite.delete())
            fixture.controller.retryCollectionChunk(operation.id, failed.id)
            awaitUntil("retry finished") { fixture.operation == null }
            assertEquals(listOf(listOf(attachment.fileName)), fixture.calls.uploads)
            assertEquals(1, fixture.calls.publishes.size)
        }

    /** A terminal Cancel needs only to remove its record when no upload token or accepted draft work remains. */
    @Test
    fun panelCancelsWithoutWritingAfterFailedTokenWrite() =
        afterFailedTokenWrite { fixture, operation, blockedWrite, _ ->
            fixture.controller.cancelCollection(operation.id)
            awaitUntil("terminal cancellation") { fixture.operation == null }
            assertTrue(blockedWrite.isDirectory)
            assertTrue(fixture.journalFiles.isEmpty())
            assertTrue(fixture.calls.uploads.isEmpty())
            assertTrue(fixture.calls.publishes.isEmpty())
        }

    /** Fails a real journal write while the first chunk is recording its token. */
    private fun afterFailedTokenWrite(
        exercise: suspend TestScope.(
            fixture: Fixture,
            operation: AttachmentCollectionOperation,
            blockedWrite: File,
            attachment: PendingAttachment,
        ) -> Unit,
    ) = lifecycle { fixture ->
        val (uri, attachment) = document(0)
        val planned = PlannedCollectionItem("first", CollectionItemKind.DOCUMENT, 64L)
        val now = fixture.registry.now()
        val operation =
            AttachmentCollectionOperation(
                id = "unwritable-token",
                accountRef = requireNotNull(fixture.controller.boundAccountRef),
                groupIdHex = fixture.controller.group.groupIdHex,
                items = listOf(CollectionItem(planned.id, uri.toString(), planned.kind)),
                chunks = planAttachmentChunks("unwritable-token", listOf(planned)),
                createdAtMs = now,
                updatedAtMs = now,
            )
        assertTrue(fixture.registry.start(operation))
        val journal = fixture.journalFiles.single()
        // Atomic writes use this temporary path. A directory there refuses writes regardless of Unix uid.
        val blockedWrite = File(journal.parentFile, "${journal.name}.tmp")
        assertTrue(blockedWrite.mkdir())
        val run =
            CollectionRun(
                operation.id,
                operation.accountRef,
                operation.groupIdHex,
                fixture.state.mediaUploadSessionEpoch(),
                caption = null,
                preparedDocuments = mapOf(uri to attachment),
            )
        val sender = launch { AttachmentCollectionSender { fixture.sender }.drive(run, null) }
        try {
            awaitUntil("journal failure and withdrawal") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            assertTrue(fixture.controller.optimisticMessages.isEmpty())
            assertTrue(fixture.calls.uploads.isEmpty())
            assertNull(requireNotNull(fixture.operation?.failedChunks?.single()).clientToken)
            exercise(fixture, operation, blockedWrite, attachment)
        } finally {
            blockedWrite.delete()
            sender.cancel()
        }
    }

    /** Skipping a failed chunk names its items skipped and ends a send that had nothing else left. */
    @Test
    fun skippingAFailedChunkEndsTheSend() =
        lifecycle(uploadFailures = setOf(2)) { fixture ->
            fixture.send(images = emptyList(), documents = List(3) { document(it) })
            awaitUntil("only the failed chunk left") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val operation = requireNotNull(fixture.operation)
            val blocked = operation.failedChunks.single()
            fixture.controller.skipCollectionChunk(operation.id, blocked.id)
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(listOf("doc-0.pdf", "doc-2.pdf"), fixture.calls.uploads.flatten())
            assertEquals(2, fixture.calls.publishes.size)
        }

    /** Cancelling after a failure keeps the sent chunks, cancels the failed one and deletes the journal. */
    @Test
    fun cancelStopsUnacceptedChunksAndClearsTheJournal() =
        lifecycle(uploadFailures = setOf(2)) { fixture ->
            fixture.send(images = emptyList(), documents = List(4) { document(it) })
            awaitUntil("only the failed chunk left") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val operation = requireNotNull(fixture.operation)
            fixture.controller.cancelCollection(operation.id)
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(listOf("doc-0.pdf", "doc-2.pdf", "doc-3.pdf"), fixture.calls.uploads.flatten())
            assertEquals(3, fixture.calls.publishes.size)
            assertTrue(fixture.journalFiles.isEmpty())
            assertFalse(fixture.controller.timeline.any { it.status == MessageStatus.Failed })
        }

    /** An account switch after chunk 1 pauses the rest instead of sending them under the wrong session. */
    @Test
    fun accountChangeAfterTheFirstChunkPausesTheRest() =
        lifecycle(onPublish = { state, attempt -> if (attempt == 1) endMediaUploadSession(state) }) { fixture ->
            fixture.send(images = emptyList(), documents = List(3) { document(it) })
            awaitUntil("operation paused") { fixture.operation?.phase == CollectionOperationPhase.PAUSED }
            assertEquals(1, fixture.calls.uploads.size)
            assertEquals(1, fixture.calls.publishes.size)
            assertEquals(1, fixture.operation?.published)
            assertTrue("a paused operation keeps its record", fixture.journalFiles.isNotEmpty())
        }

    /** A first chunk that fails after an account switch keeps its operation and its Retry (#5666). */
    @Test
    fun aFirstChunkFailingAfterAnAccountSwitchKeepsItsOperationAndRetry() {
        var uploads = 0
        lifecycle(
            uploadFailures = setOf(1),
            onUpload = { state -> if (++uploads == 1) endMediaUploadSession(state) },
        ) { fixture ->
            fixture.send(images = emptyList(), documents = List(2) { document(it) })
            awaitUntil("first chunk failed") { fixture.controller.timeline.any { it.status == MessageStatus.Failed } }
            val operation = requireNotNull(fixture.operation) { "the failed chunk keeps its operation" }
            awaitUntil("the rest paused") { fixture.operation?.phase == CollectionOperationPhase.PAUSED }
            assertEquals(listOf(0), fixture.operation?.failedChunks?.map { it.index })
            assertTrue(fixture.calls.publishes.isEmpty())
        }
    }

    /** Ends the account's media upload session, as an account switch or sign-out does. */
    private fun endMediaUploadSession(state: WhiteNoiseAppState) {
        (
            WhiteNoiseAppState::class.java
                .getDeclaredField("mediaUploadSessionLifetime")
                .apply { isAccessible = true }
                .get(state) as StalenessGuard
        ).advance()
    }

    /** The group's disappearing timer is captured for every chunk, not just the first. */
    @Test
    fun disappearingTimerAppliesToEveryChunk() {
        lifecycle(disappearingSecs = 3_600uL) { fixture ->
            fixture.send(images = emptyList(), documents = List(3) { document(it) })
            awaitUntil("every chunk published") { fixture.calls.publishes.size == 3 }
            awaitUntil("operation finished") { fixture.operation == null }
            val retention = fixture.controller.timeline.map { it.retentionAtSendSeconds }
            assertEquals(3, retention.size)
            assertTrue(retention.all { it == 3_600uL })
        }
    }

    /**
     * After the process ends, MDK is asked about each recorded token: an accepted token settles as sent, an
     * unreadable item is named, and an operation MDK accepted nothing of is left to the composer draft.
     */
    @Test
    fun restorationReconcilesTokensAndNamesUnreadableItems() =
        lifecycle { fixture ->
            val account = requireNotNull(fixture.controller.boundAccountRef)
            val group = fixture.controller.group.groupIdHex
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val planned = List(3) { PlannedCollectionItem("d$it", CollectionItemKind.DOCUMENT, 1L) }
            val base =
                AttachmentCollectionOperation(
                    id = "previous-process",
                    accountRef = account,
                    groupIdHex = group,
                    items = planned.map { CollectionItem(it.id, "content://gone/${it.id}", it.kind) },
                    chunks = planAttachmentChunks("previous-process", planned),
                    createdAtMs = System.currentTimeMillis(),
                    updatedAtMs = System.currentTimeMillis(),
                )
            val first = base.chunks[0].id
            val second = base.chunks[1].id
            val recorded =
                base
                    .withChunkToken(first, "token-1", 1L)
                    .withChunkState(first, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, 1L)
                    .withChunkToken(second, "token-2", 1L)
                    .withChunkState(second, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, 1L)
                    .copy(updatedAtMs = System.currentTimeMillis())
            journal.write(recorded)
            journal.write(base.copy(id = "never-accepted"))
            fixture.state.restoreCollectionOperations(
                account,
                group,
                readable = { uri -> !uri.endsWith("d2") },
                tokenStatus = { token ->
                    if (token == "token-1") CollectionTokenStatus.ACCEPTED else CollectionTokenStatus.NOT_ACCEPTED
                },
            )
            val restored = requireNotNull(fixture.registry.operations.value["previous-process"])
            assertNull(fixture.registry.operations.value["never-accepted"])
            assertEquals(CollectionOperationPhase.PAUSED, restored.phase)
            assertEquals(CollectionChunkState.ACCEPTED, restored.chunks[0].state)
            assertEquals(CollectionChunkState.PLANNED, restored.chunks[1].state)
            assertNull("an unaccepted token is not reused", restored.chunks[1].clientToken)
            assertEquals(setOf("d2"), restored.unrecoverableItemIds)
            assertEquals(1, restored.published)
            assertEquals(listOf("d0", "d1", "d2"), restored.items.map { it.id })
            assertTrue(fixture.calls.uploads.isEmpty())
        }

    /**
     * An operation MDK accepted nothing of, kept paused because its token could not be checked, goes back to the
     * composer draft once Resume learns the token was not accepted: nothing is sent without its caption.
     */
    @Test
    fun resumeHandsAZeroAcceptedOperationBackToTheDraftOnceItsTokenResolves() =
        lifecycle { fixture ->
            val account = requireNotNull(fixture.controller.boundAccountRef)
            val group = fixture.controller.group.groupIdHex
            val planned = List(2) { PlannedCollectionItem("d$it", CollectionItemKind.DOCUMENT, 1L) }
            val base =
                AttachmentCollectionOperation(
                    id = "unknown-first-token",
                    accountRef = account,
                    groupIdHex = group,
                    items =
                        planned.map {
                            CollectionItem(
                                it.id,
                                "content://collection.test/doc/${it.id}",
                                it.kind,
                                storedDraft = CollectionStoredDraft("native-${it.id}", 1, "application/example"),
                            )
                        },
                    chunks = planAttachmentChunks("unknown-first-token", planned),
                    createdAtMs = System.currentTimeMillis(),
                    updatedAtMs = System.currentTimeMillis(),
                )
            val first = base.chunks[0].id
            AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir).write(
                base
                    .withChunkToken(first, "token-1", 1L)
                    .withChunkState(first, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, 1L)
                    .copy(updatedAtMs = System.currentTimeMillis()),
            )
            fixture.state.restoreCollectionOperations(
                account,
                group,
                readable = { true },
                tokenStatus = { CollectionTokenStatus.UNRESOLVED },
            )
            assertEquals(
                "an unknown token keeps the record paused",
                CollectionOperationPhase.PAUSED,
                fixture.registry.operations.value["unknown-first-token"]
                    ?.phase,
            )
            fixture.registry.discard("unknown-first-token")
            assertTrue("the unresolved token keeps its draft IDs", fixture.operation != null)
            fixture.sender.resumeCollection("unknown-first-token") { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the operation is handed back") {
                fixture.registry.operations.value
                    .isEmpty()
            }
            assertTrue("nothing is sent from the collection", fixture.calls.uploads.isEmpty())
            assertNull("no item is read, skipped or reported", fixture.state.toast)
            assertTrue("its record is deleted", fixture.journalFiles.isEmpty())
        }

    /** Follow-up chunks carry the operation's agent mentions on initial runs without repeating caption prose. */
    @Test
    fun followUpChunksCarryAgentMentionsOnInitialRun() =
        lifecycle { fixture ->
            val agentNpub = "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val docs = List(3) { document(it) }
            val operation = addressedDocumentOperation(fixture, "addressed-collection", docs, listOf(agentNpub))
            assertTrue(fixture.registry.start(operation))
            val run =
                CollectionRun(
                    operation.id,
                    operation.accountRef,
                    operation.groupIdHex,
                    fixture.state.mediaUploadSessionEpoch(),
                    caption = "@$agentNpub inspect these files",
                    preparedDocuments = docs.toMap(),
                )
            val job = launch { AttachmentCollectionSender { fixture.sender }.drive(run, null) }
            try {
                awaitUntil("addressed collection finished") { fixture.operation == null }
                assertEquals(
                    listOf("@$agentNpub inspect these files", "@$agentNpub", "@$agentNpub"),
                    fixture.calls.publishes,
                )
            } finally {
                job.cancel()
            }
        }

    /** A resumed operation without caption prose still addresses every remaining chunk to its journaled mentions. */
    @Test
    fun resumedCollectionCarriesJournaledAgentMentions() =
        lifecycle { fixture ->
            val agentNpub = "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val docs = List(3) { document(it) }
            val operation = addressedDocumentOperation(fixture, "resumed-addressed", docs, listOf(agentNpub))
            val resumedOp =
                operation.withChunkState(
                    operation.chunks[0].id,
                    CollectionChunkState.ACCEPTED,
                    CollectionItemState.PUBLISHED,
                    fixture.registry.now() + 1,
                )
            assertTrue(fixture.registry.start(resumedOp))
            val run =
                CollectionRun(
                    resumedOp.id,
                    resumedOp.accountRef,
                    resumedOp.groupIdHex,
                    fixture.state.mediaUploadSessionEpoch(),
                    caption = null,
                    preparedDocuments = docs.toMap(),
                )
            val job = launch { AttachmentCollectionSender { fixture.sender }.drive(run, null) }
            try {
                awaitUntil("resumed addressed collection finished") { fixture.operation == null }
                assertEquals(listOf("@$agentNpub", "@$agentNpub"), fixture.calls.publishes)
            } finally {
                job.cancel()
            }
        }

    /**
     * A vCard sent with a standalone agent mention (blank caption or follow-up chunk) keeps both the mention and
     * contact preview fields.
     */
    @Test
    fun addressedVCardChunksKeepBothAgentMentionAndContactFields() =
        lifecycle { fixture ->
            val agentNpub = "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val contact = SharedContact(name = "Ada Lovelace", phone = "+1 555 0100", email = null)
            val vcardBytes = buildVCard(contact).toByteArray()
            val vcardDoc =
                Uri.parse("content://collection.test/doc/ada.vcf") to
                    PendingAttachment(vcardBytes, "text/vcard", "ada.vcf")
            val secondVCard = vcardDoc.copy(first = Uri.parse("content://collection.test/doc/ada2.vcf"))
            val docs = listOf(vcardDoc, document(1), secondVCard)
            val operation = addressedDocumentOperation(fixture, "addressed-vcard", docs, listOf(agentNpub))
            assertTrue(fixture.registry.start(operation))
            val run =
                CollectionRun(
                    operation.id,
                    operation.accountRef,
                    operation.groupIdHex,
                    fixture.state.mediaUploadSessionEpoch(),
                    caption = "@$agentNpub",
                    preparedDocuments = docs.toMap(),
                )
            val job = launch { AttachmentCollectionSender { fixture.sender }.drive(run, null) }
            try {
                awaitUntil("addressed vcard collection finished") { fixture.operation == null }
                val expectedVCardCaption = "@$agentNpub\nAda Lovelace\n+1 555 0100"
                assertEquals(
                    listOf(expectedVCardCaption, "@$agentNpub", expectedVCardCaption),
                    fixture.calls.publishes,
                )
                assertEquals(contact, parseSharedContactFromText(expectedVCardCaption))
            } finally {
                job.cancel()
            }
        }

    private fun addressedDocumentOperation(
        fixture: Fixture,
        id: String,
        docs: List<Pair<Uri, PendingAttachment>>,
        mentions: List<String>,
    ): AttachmentCollectionOperation {
        val planned = docs.indices.map { PlannedCollectionItem("d$it", CollectionItemKind.DOCUMENT, 64L) }
        val now = fixture.registry.now()
        return AttachmentCollectionOperation(
            id = id,
            accountRef = requireNotNull(fixture.controller.boundAccountRef),
            groupIdHex = fixture.controller.group.groupIdHex,
            items =
                planned.mapIndexed { index, item ->
                    CollectionItem(item.id, docs[index].first.toString(), item.kind)
                },
            chunks = planAttachmentChunks(id, planned),
            createdAtMs = now,
            updatedAtMs = now,
            followUpAgentMentions = mentions,
        )
    }

    private companion object {
        const val AWAIT_ROUNDS = 5_000
        const val AWAIT_SLEEP_MS = 1L
    }
}
