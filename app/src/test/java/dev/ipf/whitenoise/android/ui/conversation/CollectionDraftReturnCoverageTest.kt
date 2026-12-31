package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionStoredDraft
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withChunkToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises collection ownership and the revision used to refresh a mounted composer. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CollectionDraftReturnCoverageTest {
    /** A cancel can return an uploading file only after the send attempt has settled. */
    @Test
    fun lastUploadingDocumentReturnsWhenCancellationSettles() =
        verifyCollectionDocumentReturn { controller, operation, _ ->
            controller.cancelCollection(operation.id)
            operation.withChunkState(
                operation.chunks.single().id,
                CollectionChunkState.CANCELLED,
                CollectionItemState.CANCELLED,
                operation.updatedAtMs,
            )
        }

    /** A queued original returns immediately while a separately uploading PDF stays hidden. */
    @Test
    fun queuedDocumentReturnsBeforeTheUploadingDocumentSettles() =
        verifyCollectionDocumentReturn(
            documentCount = 2,
            returnedBeforeSettlement = listOf("notes-1.pdf"),
        ) { controller, operation, _ ->
            controller.cancelCollection(operation.id)
            val cancelling = requireNotNull(controller.appState.attachmentCollections.operations.value[operation.id])
            assertEquals(CollectionItemState.CANCELLED, cancelling.items.last().state)
            cancelling.withChunkState(
                cancelling.chunks.first().id,
                CollectionChunkState.CANCELLED,
                CollectionItemState.CANCELLED,
                cancelling.updatedAtMs,
            )
        }

    /** Cancelling a queued copy keeps its original hidden until the accepted copy settles. */
    @Test
    fun cancelledDuplicateReturnsAfterItsUploadingCopyIsAccepted() =
        verifyCollectionDocumentReturn(repeatFirstDocument = true) { controller, operation, _ ->
            controller.cancelCollection(operation.id)
            val cancelling = requireNotNull(controller.appState.attachmentCollections.operations.value[operation.id])
            assertEquals(CollectionItemState.CANCELLED, cancelling.items.last().state)
            cancelling.withChunkState(
                cancelling.chunks.first().id,
                CollectionChunkState.ACCEPTED,
                CollectionItemState.PUBLISHED,
                cancelling.updatedAtMs,
            )
        }

    /** Dismissing a failed bubble settles its stored file without a separate composer action. */
    @Test
    fun discardingFailedUploadReturnsTheStoredDocument() =
        verifyCollectionDocumentReturn(failed = true) { controller, operation, _ ->
            val app = controller.appState
            val registry = app.attachmentCollections
            val chunk = operation.chunks.single()
            val token = "failed-document-upload"
            val key = collectionChunkKey(token)
            val record = TimelineProjector.toAppMessageRecord(timelineRecord(token, 1uL))
            val row = TimelineMessage(key, record, MessageStatus.Failed)
            registry.update(operation.id) { it.withChunkToken(chunk.id, token, registry.now()) }
            controller.optimisticMessages[key] = row
            val run = CollectionRun(operation.id, "account", operation.groupIdHex, app.mediaUploadSessionEpoch(), null)
            val sender = ConversationMediaSender(app, controller, app.appContext, onRevealSent = {})
            val drive = backgroundScope.launch { AttachmentCollectionSender { sender }.drive(run, lease = null) }
            try {
                runCurrent()
                assertTrue("runner is waiting on the failed row", drive.isActive)
                controller.discardFailedSend(row)
                assertNull(controller.optimisticMessages[key])
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertTrue("runner settled the discarded row", drive.isCompleted)
                assertNull(registry.operations.value[operation.id])
            } finally {
                drive.cancelAndJoin()
            }
            null
        }

    /** The collection's Skip failed action returns the original even when there is no upload bubble. */
    @Test
    fun skippingFailedChunkReturnsTheStoredDocument() =
        verifyCollectionDocumentReturn(failed = true) { controller, operation, _ ->
            controller.skipCollectionChunk(operation.id, operation.chunks.single().id)
            null
        }

    /** An accepted upload retains ownership when the same attempt settles after a cancel. */
    @Test
    fun lateAcceptanceAfterCancellationKeepsTheOriginalHidden() =
        verifyCollectionDocumentReturn(returnsDocument = false) { controller, operation, _ ->
            controller.cancelCollection(operation.id)
            operation.withChunkState(
                operation.chunks.single().id,
                CollectionChunkState.ACCEPTED,
                CollectionItemState.PUBLISHED,
                operation.updatedAtMs,
            )
        }

    /** The switch wakes the waiting sender. Both originals return before a stale Retry can run. */
    @Test
    fun accountSwitchReturnsTheOriginalsBeforeRetryInTheReopenedComposer() =
        verifyCollectionDocumentReturn(failed = true, documentCount = 2) { controller, operation, reopenComposer ->
            val app = controller.appState
            val run = CollectionRun(operation.id, "account", operation.groupIdHex, app.mediaUploadSessionEpoch(), null)
            val sender = ConversationMediaSender(app, controller, app.appContext, onRevealSent = {})
            // Both documents failed before admission. No pending upload can wake this runner for us.
            app.attachmentCollections.update(operation.id) {
                it.withChunkState(
                    it.chunks.last().id,
                    CollectionChunkState.FAILED,
                    CollectionItemState.FAILED,
                    app.attachmentCollections.now(),
                )
            }
            val drive = backgroundScope.launch { AttachmentCollectionSender { sender }.drive(run, lease = null) }
            try {
                runCurrent()
                assertTrue("runner is waiting on the pre-token failure", drive.isActive)
                app.switchMediaSessionForTest("other-account")
                app.switchMediaSessionForTest("account")
                runCurrent()
                assertTrue("the switch alone wakes the stale runner", drive.isCompleted)
                assertNull(app.attachmentCollections.operations.value[operation.id])
                reopenComposer()
                controller.retryCollectionChunk(operation.id, operation.chunks.first().id)
                assertNull(app.attachmentCollections.operations.value[operation.id])
            } finally {
                drive.cancelAndJoin()
            }
            null
        }

    /** Observes the composer already mounted when the operation settles. */
    private fun verifyCollectionDocumentReturn(
        returnsDocument: Boolean = true,
        failed: Boolean = false,
        documentCount: Int = 1,
        repeatFirstDocument: Boolean = false,
        returnedBeforeSettlement: List<String> = emptyList(),
        settle: suspend TestScope.(
            ConversationController,
            AttachmentCollectionOperation,
            reopenComposer: suspend () -> Unit,
        ) -> AttachmentCollectionOperation?,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val group = conversationTimelineTestGroup()
        val groupId = group.groupIdHex
        val documents =
            List(documentCount) { index ->
                nativeAttachment("native-$index", "notes-$index.pdf", "application/pdf")
            }
        val gateway = DraftRestoreRemovalGateway(MessageDraftFfi(groupId, "", null, documents, 1L, 1L))
        val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
        Dispatchers.setMain(dispatcher)
        val app = createDraftRestoreTestApp(context, repository)
        try {
            val controller = ConversationController(appState = app, initialGroup = group)

            /** Opens another composer while leaving the send attached to the app. */
            fun restoreOwner() =
                ConversationMediaDraftState(
                    app,
                    controller,
                    context,
                    backgroundScope,
                    PhotoEditorMessages("", "", "", ""),
                )

            val registry = app.attachmentCollections
            val selected = if (repeatFirstDocument) documents + documents.first() else documents
            val operation = uploadingOrFailedDocuments(groupId, selected, registry.now(), failed)
            assertTrue(registry.start(operation))
            var owner = restoreOwner()

            /** Native restore has read the draft while the collection still owns its originals. */
            suspend fun verifyHidden() {
                owner.updateInputs(emptyList(), emptyList(), "account")
                val before = requireNotNull(owner.restorePersistedAttachments())
                assertTrue(before.documentUris.isEmpty())
            }

            verifyHidden()

            settle(controller, operation) {
                owner.dispose()
                owner = restoreOwner()
                owner.updateInputs(emptyList(), emptyList(), "account")
            }?.let { finished ->
                drainCollectionRelease()
                val stillUploading = owner.restorePersistedAttachments()
                val intermediate = stillUploading?.documentUris.orEmpty()
                val intermediateNames = intermediate.map { owner.preparedDocumentAttachments()[it]?.fileName }
                assertEquals(returnedBeforeSettlement, intermediateNames)
                if (intermediate.isNotEmpty()) owner.updateInputs(emptyList(), intermediate, "account")
                registry.update(operation.id) { finished.copy(cancelRequested = it.cancelRequested) }
            }
            drainCollectionRelease()
            assertEquals(documents, gateway.current?.mediaAttachments)
            val returned = owner.restorePersistedAttachments()
            if (returnsDocument) {
                val restored = requireNotNull(returned) { "settlement must refresh the mounted composer" }
                val remaining = documents.map { it.fileName } - returnedBeforeSettlement.toSet()
                assertReturnedDocumentsCanBeRemoved(
                    owner,
                    restored.documentUris,
                    returnedBeforeSettlement + remaining,
                    gateway,
                )
            } else {
                assertNull(returned)
                assertTrue(owner.preparedDocumentAttachments().isEmpty())
                assertTrue(documents.all { it.id in app.collectionOwnedDraftIds("account", groupId) })
            }
        } finally {
            withContext(NonCancellable) {
                app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
            }
            Dispatchers.resetMain()
        }
    }

    /** Waits for the saved release and its Main notification before the mounted composer reads again. */
    private fun TestScope.drainCollectionRelease() {
        awaitAttachmentCollectionJournal()
        runCurrent()
    }

    /** Models separately sent PDFs whose stored originals still belong to the collection. */
    private fun uploadingOrFailedDocuments(
        groupId: String,
        documents: List<MessageDraftAttachmentFfi>,
        now: Long,
        failed: Boolean,
    ): AttachmentCollectionOperation {
        val id = "return-native-document"
        val items =
            documents.mapIndexed { index, document ->
                val bytes = document.plaintext.size.toLong()
                val original = CollectionStoredDraft(document.id, bytes, document.mediaType, fileBacked = false)
                CollectionItem(
                    "pick-$index",
                    "content://collection.test/notes-$index.pdf",
                    CollectionItemKind.DOCUMENT,
                    storedDraft = original,
                )
            }
        val selection = items.map { PlannedCollectionItem(it.id, it.kind, it.storedDraft?.byteCount) }
        val chunks = planAttachmentChunks(id, selection)
        return AttachmentCollectionOperation(
            id = id,
            accountRef = "account",
            groupIdHex = groupId,
            items = items,
            chunks = chunks,
            createdAtMs = now,
            updatedAtMs = now,
        ).withChunkState(
            chunks.first().id,
            if (failed) CollectionChunkState.FAILED else CollectionChunkState.UPLOADING,
            if (failed) CollectionItemState.FAILED else CollectionItemState.UPLOADING,
            now,
        )
    }

    /** Removes the restored documents through the composer and observes the persisted draft disappearing. */
    private fun TestScope.assertReturnedDocumentsCanBeRemoved(
        owner: ConversationMediaDraftState,
        documents: List<Uri>,
        expectedFileNames: List<String>,
        gateway: DraftRestoreRemovalGateway,
    ) {
        assertEquals(expectedFileNames, documents.map { owner.preparedDocumentAttachments()[it]?.fileName })
        var pending = documents
        for (document in documents) {
            owner.updateInputs(emptyList(), pending, "account")
            owner.releasePreparedDocument(document)
            pending = pending - document
            advanceUntilIdle()
        }
        assertNull(gateway.current)
    }
}
