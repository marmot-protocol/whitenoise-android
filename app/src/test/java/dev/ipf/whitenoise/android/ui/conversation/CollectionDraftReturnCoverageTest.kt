package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionStoredDraft
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withChunkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
        verifyCollectionDocumentReturn { controller, operation ->
            controller.cancelCollection(operation.id)
            operation.withChunkState(
                operation.chunks.single().id,
                CollectionChunkState.CANCELLED,
                CollectionItemState.CANCELLED,
                operation.updatedAtMs,
            )
        }

    /** Dismissing a failed bubble settles its stored file without a separate composer action. */
    @Test
    fun discardingFailedUploadReturnsTheStoredDocument() =
        verifyCollectionDocumentReturn(failed = true) { _, operation ->
            operation.skipItems(setOf(operation.items.single().id), operation.updatedAtMs)
        }

    /** The collection's Skip failed action returns the original even when there is no upload bubble. */
    @Test
    fun skippingFailedChunkReturnsTheStoredDocument() =
        verifyCollectionDocumentReturn(failed = true) { controller, operation ->
            controller.skipCollectionChunk(operation.id, operation.chunks.single().id)
            null
        }

    /** An accepted upload retains ownership when the same attempt settles after a cancel. */
    @Test
    fun lateAcceptanceAfterCancellationKeepsTheOriginalHidden() =
        verifyCollectionDocumentReturn(returnsDocument = false) { controller, operation ->
            controller.cancelCollection(operation.id)
            operation.withChunkState(
                operation.chunks.single().id,
                CollectionChunkState.ACCEPTED,
                CollectionItemState.PUBLISHED,
                operation.updatedAtMs,
            )
        }

    /** Observes the same restore owner before and after the operation settles. */
    private fun verifyCollectionDocumentReturn(
        returnsDocument: Boolean = true,
        failed: Boolean = false,
        settle: suspend (ConversationController, AttachmentCollectionOperation) -> AttachmentCollectionOperation?,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val group = conversationTimelineTestGroup()
        val groupId = group.groupIdHex
        val document = nativeAttachment("native-document", "notes.pdf", "application/pdf")
        val gateway = DraftRestoreRemovalGateway(MessageDraftFfi(groupId, "", null, listOf(document), 1L, 1L))
        val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
        Dispatchers.setMain(dispatcher)
        val app = createDraftRestoreTestApp(context, repository)
        try {
            val controller = ConversationController(appState = app, initialGroup = group)
            val owner =
                ConversationMediaDraftState(
                    app,
                    controller,
                    context,
                    backgroundScope,
                    PhotoEditorMessages("", "", "", ""),
                )
            val registry = app.attachmentCollections
            val operation = uploadingOrFailedDocument(groupId, document, registry.now(), failed)
            assertTrue(registry.start(operation))
            owner.updateInputs(emptyList(), emptyList(), "account")
            val before = requireNotNull(owner.restorePersistedAttachments())
            assertTrue(before.documentUris.isEmpty())

            val otherRevision = app.nativeComposerCleanupRevision("other-account", groupId)
            settle(controller, operation)?.let { finished ->
                val stillUploading = owner.restorePersistedAttachments()
                assertTrue(stillUploading?.documentUris.orEmpty().isEmpty())
                registry.update(operation.id) { finished.copy(cancelRequested = it.cancelRequested) }
            }
            assertEquals(otherRevision, app.nativeComposerCleanupRevision("other-account", groupId))
            assertEquals(listOf(document), gateway.current?.mediaAttachments)
            val returned = owner.restorePersistedAttachments()
            if (returnsDocument) {
                val restored = requireNotNull(returned) { "settlement must refresh the mounted composer" }
                assertReturnedDocumentCanBeRemoved(owner, restored.documentUris.single(), gateway)
            } else {
                assertNull(returned)
                assertTrue(owner.preparedDocumentAttachments().isEmpty())
                assertTrue(document.id in app.collectionOwnedDraftIds("account", groupId))
            }
        } finally {
            withContext(NonCancellable) {
                app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
            }
            Dispatchers.resetMain()
        }
    }

    /** Models one separately sent PDF whose stored original still belongs to the collection. */
    private fun uploadingOrFailedDocument(
        groupId: String,
        document: MessageDraftAttachmentFfi,
        now: Long,
        failed: Boolean,
    ): AttachmentCollectionOperation {
        val id = "return-native-document"
        val byteCount = document.plaintext.size.toLong()
        val item = PlannedCollectionItem("pick", CollectionItemKind.DOCUMENT, byteCount)
        val chunks = planAttachmentChunks(id, listOf(item))
        val source = CollectionStoredDraft(document.id, byteCount, document.mediaType, fileBacked = false)
        val storedItem = CollectionItem(item.id, "content://collection.test/notes.pdf", item.kind, storedDraft = source)
        return AttachmentCollectionOperation(
            id = id,
            accountRef = "account",
            groupIdHex = groupId,
            items = listOf(storedItem),
            chunks = chunks,
            createdAtMs = now,
            updatedAtMs = now,
        ).withChunkState(
            chunks.single().id,
            if (failed) CollectionChunkState.FAILED else CollectionChunkState.UPLOADING,
            if (failed) CollectionItemState.FAILED else CollectionItemState.UPLOADING,
            now,
        )
    }

    /** Removes the restored URI through the composer and observes the persisted draft disappearing. */
    private fun TestScope.assertReturnedDocumentCanBeRemoved(
        owner: ConversationMediaDraftState,
        document: Uri,
        gateway: DraftRestoreRemovalGateway,
    ) {
        val prepared = owner.preparedDocumentAttachments().values.single()
        assertEquals("notes.pdf", prepared.fileName)
        owner.updateInputs(emptyList(), listOf(document), "account")
        owner.releasePreparedDocument(document)
        advanceUntilIdle()
        assertNull(gateway.current)
    }
}
