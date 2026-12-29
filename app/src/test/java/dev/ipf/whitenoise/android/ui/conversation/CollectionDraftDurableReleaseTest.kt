package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.AttachmentCollectionRegistry
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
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
import dev.ipf.whitenoise.android.state.resumedWithout
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withChunkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

                val revision = app.nativeComposerCleanupRevision(operation.accountRef, operation.groupIdHex)
                assertTrue(blockedWrite.delete() && unwritable.delete())
                // No composer restore or navigation is allowed to trigger this retry.
                awaitScheduledSkip(context, operation)
                runCurrent()
                assertTrue(app.nativeComposerCleanupRevision(operation.accountRef, operation.groupIdHex) > revision)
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

    /** Cold restore cannot resume a discarded private document even if the old metadata still exists. */
    @Test
    fun failedDiscardUnlinkMakesTheOldPrivateDocumentUnrecoverable() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val group = conversationTimelineTestGroup()
            val gateway = DraftRestoreRemovalGateway(null)
            val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings), dispatcher)
            val sources = CollectionDraftSourceFiles(context.cacheDir)
            val blockUnlink = AtomicBoolean(true)
            val released = CompletableFuture<Pair<String, String>>()
            val journal =
                AttachmentCollectionJournal(
                    context.noBackupFilesDir,
                    draftSources = sources,
                    unlinkMetadata = { metadata ->
                        if (blockUnlink.get()) throw IOException("metadata is temporarily read-only")
                        Files.deleteIfExists(metadata.toPath())
                    },
                )
            val registry =
                AttachmentCollectionRegistry(
                    journal,
                    onDraftOriginalsReleased = { account, groupId -> released.complete(account to groupId) },
                )
            val (before, copy) = pausedCollectionWithPrivateDocument(context, group.groupIdHex, registry.now(), sources)
            val queued = before.items.last()
            Dispatchers.setMain(dispatcher)
            val restarted = createDraftRestoreTestApp(context, repository)
            try {
                assertTrue(withContext(Dispatchers.IO) { canReadCollectionUri(context, queued.uri) })
                assertTrue(registry.start(before))
                assertTrue(registry.discard(before.id))
                awaitAttachmentCollectionJournal()
                assertNull(registry.operations.value[before.id])
                assertTrue("fault leaves the metadata behind", journal.contains(before))
                assertFalse("discard must remove the operation's private copy", copy.exists())
                assertFalse("failed unlink still fences ownership", released.isDone)

                restarted.restoreCollectionOperations(
                    before.accountRef,
                    before.groupIdHex,
                    readable = { canReadCollectionUri(context, it) },
                    tokenStatus = { error("fixture has no unresolved tokens") },
                )
                val recovered = requireNotNull(restarted.attachmentCollections.operations.value[before.id])
                assertEquals(setOf(queued.id), recovered.unrecoverableItemIds)
                assertNull(recovered.resumedWithout(recovered.unrecoverableItemIds, 1, recovered.updatedAtMs).nextChunk)

                blockUnlink.set(false)
                val refreshedOwner = withContext(Dispatchers.IO) { released.get(8, TimeUnit.SECONDS) }
                assertEquals(before.accountRef to before.groupIdHex, refreshedOwner)
                assertFalse(journal.contains(before))
            } finally {
                blockUnlink.set(false)
                copy.delete()
                journal.delete(before.accountRef, before.groupIdHex, before.id)
                withContext(NonCancellable) {
                    restarted.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
                }
                Dispatchers.resetMain()
            }
        }

    /** Prepares an accepted first send with one queued, operation-owned private copy. */
    private fun pausedCollectionWithPrivateDocument(
        context: Context,
        groupId: String,
        now: Long,
        sources: CollectionDraftSourceFiles,
    ): Pair<AttachmentCollectionOperation, File> {
        val original = collectionWithFailedSecondDocument(groupId, now)
        val skipped = original.skipItems(setOf(original.items[1].id), now)
        val position = skipped.items.lastIndex
        val copy = sources.fileFor(context, skipped, position, ".pdf")
        assertTrue(copy.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        copy.writeBytes(byteArrayOf(1, 2, 3))
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy).toString()
        val last = skipped.items[position]
        val queued = last.copy(uri = uri, storedDraft = last.storedDraft?.copy(fileBacked = true))
        return skipped.copy(items = skipped.items.dropLast(1) + queued, paused = true) to copy
    }

    /** Reads the journal directly, without calling the restore path that also requests a retry. */
    private suspend fun awaitScheduledSkip(
        context: Context,
        operation: AttachmentCollectionOperation,
    ) = withContext(Dispatchers.IO) {
        val disk = AttachmentCollectionJournal(context.noBackupFilesDir)
        withTimeout(8_000L) {
            fun recorded() =
                disk
                    .read(operation.accountRef, operation.groupIdHex)
                    .single()
                    .chunks[1]
                    .state
            while (recorded() != CollectionChunkState.SKIPPED) delay(25)
        }
        awaitAttachmentCollectionJournal()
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
