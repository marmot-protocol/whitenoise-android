package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.withChunkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Collection-owned draft files stay hidden until the journal can no longer resume them. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CollectionDraftDurableReleaseTest {
    /** A Skip write failure cannot release a private copy for removal while a cold restart can still retry it. */
    @Test
    fun failedSkipWriteKeepsTheOriginalHiddenUntilTheReleaseIsSaved() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val group = conversationTimelineTestGroup()
            val skipped = nativeAttachment("failed-file", "failed.pdf", PDF)
            val queued = nativeAttachment("next-file", "next.pdf", PDF)
            val draft = MessageDraftFfi(group.groupIdHex, "", null, listOf(skipped, queued), 1L, 1L)
            val gateway = DraftRestoreRemovalGateway(draft)
            val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
            Dispatchers.setMain(dispatcher)
            val app = createDraftRestoreTestApp(context, repository)
            try {
                val controller = ConversationController(appState = app, initialGroup = group)
                val registry = app.attachmentCollections
                val operation = collectionWithFailedSecondDocument(group.groupIdHex, registry.now())
                assertTrue(registry.start(operation))
                val editorMessages = PhotoEditorMessages("", "", "", "")

                /** Starts the production draft state for an open conversation composer. */
                fun openComposer() =
                    ConversationMediaDraftState(app, controller, context, backgroundScope, editorMessages)
                        .also { it.updateInputs(emptyList(), emptyList(), "account") }

                val mounted = openComposer()
                assertTrue(requireNotNull(mounted.restorePersistedAttachments()).documentUris.isEmpty())
                val directory = File(context.noBackupFilesDir, "attachment_collections")
                val record = directory.walkTopDown().single { it.isFile && it.extension == "json" }
                val unwritable = File(record.parentFile, record.name + ".tmp")
                assertTrue(unwritable.mkdir())
                // A restore sweeps empty directories. Keep the obstruction until the test permits a retry.
                val blockedWrite = record.copyTo(File(unwritable, record.name))

                controller.skipCollectionChunk(operation.id, operation.chunks[1].id)
                awaitAttachmentCollectionJournal()
                val mountedAfterSkip = mounted.restorePersistedAttachments()?.documentUris.orEmpty()
                val reopened = openComposer()
                val reopenedAfterSkip = requireNotNull(reopened.restorePersistedAttachments()).documentUris
                assertEquals(
                    "an unrecorded skip cannot offer the document",
                    listOf(0, 0),
                    listOf(mountedAfterSkip.size, reopenedAfterSkip.size),
                )
                assertRestartedOwnership(context, repository, operation, CollectionChunkState.FAILED)

                assertTrue(blockedWrite.delete() && unwritable.delete())
                listOf(reopened, mounted).forEach { composer ->
                    val restored = requireNotNull(composer.restorePersistedAttachments())
                    assertEquals(
                        listOf("failed.pdf"),
                        restored.documentUris.map { composer.preparedDocumentAttachments()[it]?.fileName },
                    )
                }
                assertRestartedOwnership(context, repository, operation, CollectionChunkState.SKIPPED)
                mounted.dispose()
                reopened.dispose()
            } finally {
                withContext(NonCancellable) {
                    app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
                }
                Dispatchers.resetMain()
            }
        }

    /** A fresh app state recovers only the release present on disk and applies the same composer ownership rules. */
    private suspend fun assertRestartedOwnership(
        context: Context,
        repository: MessageDraftRepository,
        operation: AttachmentCollectionOperation,
        expected: CollectionChunkState,
    ) {
        val restarted = createDraftRestoreTestApp(context, repository)
        try {
            restarted.restoreCollectionOperations(operation.accountRef, operation.groupIdHex, readable = { true })
            val recovered = requireNotNull(restarted.attachmentCollections.operations.value[operation.id])
            assertEquals(expected, recovered.chunks[1].state)
            assertEquals(
                expected == CollectionChunkState.FAILED,
                "failed-file" in restarted.collectionOwnedDraftIds(operation.accountRef, operation.groupIdHex),
            )
        } finally {
            withContext(NonCancellable) {
                restarted.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    /** The accepted first document leaves a failed and queued document under collection ownership. */
    private fun collectionWithFailedSecondDocument(
        groupId: String,
        now: Long,
    ): AttachmentCollectionOperation {
        val id = "durable-release"
        val items =
            listOf("sent-file", "failed-file", "next-file").mapIndexed { index, nativeId ->
                CollectionItem(
                    "pick-$index",
                    "content://collection.test/document-$index",
                    CollectionItemKind.DOCUMENT,
                    storedDraft = CollectionStoredDraft(nativeId, 20L, PDF, consumed = index == 0),
                )
            }
        val chunks = planAttachmentChunks(id, items.map { PlannedCollectionItem(it.id, it.kind, 20L) })
        return AttachmentCollectionOperation(id, "account", groupId, items, chunks, now, now)
            .withChunkState(chunks[0].id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
            .withChunkState(chunks[1].id, CollectionChunkState.FAILED, CollectionItemState.FAILED, now)
    }

    private companion object {
        const val PDF = "application/pdf"
    }
}
