package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.finishCollectionDraftCleanup
import dev.ipf.whitenoise.android.ui.profile.personTestGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Exercises durable Cancel on both sides of the real collection-to-native admission boundary. */
@RunWith(RobolectricTestRunner::class)
class AttachmentCollectionNativeAdmissionTest {
    @get:Rule val cancellationJournalFiles = TemporaryFolder()

    /** Verifies that a journaled Cancel stops a collection's first prepared-media admission. */
    @Test
    fun collectionCancelStopsFirstPreparedMediaAdmission() =
        runBlocking {
            val group = personTestGroup("group", "Team", members = null).group
            val file = draftAttachment("pending-original")
            val engine = DraftUploadEngine(content("album caption", file))
            val app = storedDraftAcceptanceAppState(engine, marmotIoDispatcher = Dispatchers.Unconfined)
            val controller = ConversationController(app, initialGroup = group)
            val registry = app.attachmentCollections
            val operation = oneChunkWithStoredDraft(group.groupIdHex, file, registry.now())
            try {
                assertTrue(registry.start(operation))
                val retained = RetainedMediaUpload(emptyList(), "album caption")
                retained.draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
                val (cancellation, admission) =
                    withBlockedCollectionJournal(cancellationJournalFiles.newFolder(), operation) {
                        val cancelling =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                controller.cancelCollection(operation.id)
                            }
                        assertTrue(registry.cancellations.isRecording(operation.id))
                        val admitting =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                runCatching {
                                    controller.admitRetainedMedia("acct", emptyList(), retained, "caption-token")
                                }
                            }
                        assertTrue("localSendStatus" in engine.calls)
                        assertNull("Prepared media reached the engine while Cancel was pending", engine.admittedToken)
                        assertFalse(admitting.isCompleted)
                        cancelling to admitting
                    }
                cancellation.await()
                assertTrue(admission.await().exceptionOrNull() is OptimisticSendCancelledException)
                assertNull(engine.admittedToken)
            } finally {
                registry.discard(operation.id)
                awaitAttachmentCollectionJournal()
                app.mutationsScope.cancel()
            }
        }

    /** Once native admission starts, Cancel waits before writing its snapshot and acceptance still wins. */
    @Test
    fun nativeAdmissionFinishesBeforeCancelRecordsItsSnapshot() = checkAdmissionFence(cancelHostWait = false)

    /** The native submission owns its transaction even if its Android caller is cancelled. */
    @Test
    fun cancellingTheHostWaitCannotUnlockNativeAdmission() = checkAdmissionFence(cancelHostWait = true)

    private fun checkAdmissionFence(cancelHostWait: Boolean) =
        runBlocking {
            val group = personTestGroup("group", "Team", members = null).group
            val file = draftAttachment("pending-original")
            val engine = DraftUploadEngine(content("album caption", file))
            val app = storedDraftAcceptanceAppState(engine, marmotIoDispatcher = Dispatchers.Unconfined)
            val controller = ConversationController(app, initialGroup = group)
            val registry = app.attachmentCollections
            val operation = oneChunkWithStoredDraft(group.groupIdHex, file, registry.now())
            val dispatchEntered = CompletableDeferred<Unit>()
            val releaseDispatch = CompletableDeferred<Unit>()
            engine.onAdmission = {
                dispatchEntered.complete(Unit)
                releaseDispatch.await()
            }
            try {
                assertTrue(registry.start(operation))
                val retained =
                    RetainedMediaUpload(emptyList(), "album caption").apply {
                        draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
                        draftSendClearToken = app.captureDraftForSend("acct", group.groupIdHex)
                    }
                val admitting =
                    async {
                        controller.admitRetainedMedia("acct", emptyList(), retained, "caption-token")
                    }
                dispatchEntered.await()
                if (cancelHostWait) admitting.cancel()
                val cancelling =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.cancelCollection(operation.id)
                    }
                try {
                    withContext(Dispatchers.IO) { awaitAttachmentCollectionJournal() }
                    assertFalse(registry.cancellations.isRecording(operation.id))
                    assertFalse(
                        registry.operations.value
                            .getValue(operation.id)
                            .cancelRequested,
                    )
                    assertFalse(cancelling.isCompleted)
                    assertNull(engine.admittedToken)
                } finally {
                    releaseDispatch.complete(Unit)
                }
                admitting.join()
                cancelling.await()
                assertEquals("caption-token", engine.admittedToken)
                assertNull(engine.current)
            } finally {
                app.mutationsScope.cancel()
            }
        }

    /** A failed admission with an unavailable status probe remains recoverable through Cancel and process restart. */
    @Test
    fun cancelKeepsFailedNativeTokenForLateAcceptedDraftCleanup() =
        runBlocking {
            val group = personTestGroup("group", "Team", members = null).group
            val file = draftAttachment("late-original")
            val engine = DraftUploadEngine(content("album caption", file))
            val app = storedDraftAcceptanceAppState(engine)
            val controller = ConversationController(app, initialGroup = group)
            val registry = app.attachmentCollections
            val journal = AttachmentCollectionJournal(app.appContext.noBackupFilesDir)
            val operation = oneChunkWithStoredDraft(group.groupIdHex, file, registry.now())
            engine.onAdmission = { engine.rejectStatusProbe = true }
            engine.rejectAdmissionResponse = true
            try {
                assertTrue(registry.start(operation))
                val retained =
                    RetainedMediaUpload(emptyList(), "album caption").apply {
                        draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
                        draftSendClearToken = app.captureDraftForSend("acct", group.groupIdHex)
                    }
                val result =
                    runCatching {
                        controller.admitRetainedMedia("acct", emptyList(), retained, "caption-token")
                    }
                assertTrue(result.exceptionOrNull() is MarmotKitException)
                registry.update(operation.id) {
                    it.withChunkState(
                        it.chunks.single().id,
                        CollectionChunkState.FAILED,
                        CollectionItemState.FAILED,
                        registry.now(),
                    )
                }
                controller.cancelCollection(operation.id)
                val live = requireNotNull(registry.operations.value[operation.id])
                assertTrue(live.paused)
                assertFalse(live.canDiscard)
                awaitAttachmentCollectionJournal()
                val cancelled = journal.read("acct", group.groupIdHex).single()
                assertTrue(cancelled.cancelRequested)
                assertTrue(cancelled.paused)
                assertEquals("caption-token", cancelled.chunks.single().clientToken)
                assertEquals(CollectionChunkState.FAILED, cancelled.chunks.single().state)
                assertEquals(content("album caption", file), engine.current)
                engine.rejectStatusProbe = false
                restartAndReconcileStoredDraft(engine)
                assertNull(engine.current)
                assertEquals(1, engine.calls.count { it == "admit" })
            } finally {
                registry.discard(operation.id)
                awaitAttachmentCollectionJournal()
                app.mutationsScope.cancel()
            }
        }

    /** A last chunk accepted during Cancel immediately removes its original and caption from the live draft. */
    @Test
    fun acceptedChunkCleansItsDraftAfterPendingCancel() =
        runBlocking {
            val group = personTestGroup("group", "Team", members = null).group
            val file = draftAttachment("accepted-original")
            val engine = DraftUploadEngine(content("album caption", file))
            val app = storedDraftAcceptanceAppState(engine)
            val controller = ConversationController(app, initialGroup = group)
            val registry = app.attachmentCollections
            val operation = oneChunkWithStoredDraft(group.groupIdHex, file, registry.now())
            try {
                assertTrue(registry.start(operation))
                val retained =
                    RetainedMediaUpload(emptyList(), "album caption").apply {
                        draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
                        draftSendClearToken = app.captureDraftForSend("acct", group.groupIdHex)
                    }
                controller.admitRetainedMedia("acct", emptyList(), retained, "caption-token")
                val (cancel, cleanup) =
                    withBlockedCollectionJournal(cancellationJournalFiles.newFolder(), operation) {
                        val cancelling =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                controller.cancelCollection(operation.id)
                            }
                        registry.update(operation.id) {
                            it.withChunkState(
                                operation.chunks.single().id,
                                CollectionChunkState.ACCEPTED,
                                CollectionItemState.PUBLISHED,
                                registry.now(),
                            )
                        }
                        val cleaning =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                app.finishCollectionDraftCleanup(operation.id)
                            }
                        assertEquals(content("album caption", file), engine.current)
                        cancelling to cleaning
                    }
                cancel.await()
                cleanup.await()
                assertNull(engine.current)
                assertNull(registry.operations.value[operation.id])
            } finally {
                registry.discard(operation.id)
                awaitAttachmentCollectionJournal()
                app.mutationsScope.cancel()
            }
        }

    /** A reopened composer has no original acceptance callback but still loses the exact accepted caption. */
    @Test
    fun cancelReconcilesLateAcceptanceIntoReopenedComposer() = checkReopenedCaption(newerCaption = null)

    /** A newer caption save in the reopened composer survives the old token's late acceptance. */
    @Test
    fun cancelKeepsNewerCaptionInReopenedComposer() = checkReopenedCaption(newerCaption = "new draft")

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkReopenedCaption(newerCaption: String?) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val group = personTestGroup("group", "Team", members = null).group
            val file = draftAttachment("late-original")
            val engine = DraftUploadEngine(content("album caption", file))
            val app = storedDraftAcceptanceAppState(engine)
            val controller = ConversationController(app, initialGroup = group)
            val registry = app.attachmentCollections
            val operation = oneChunkWithStoredDraft(group.groupIdHex, file, registry.now())
            engine.onAdmission = { engine.rejectStatusProbe = true }
            engine.rejectAdmissionResponse = true
            try {
                assertTrue(registry.start(operation))
                val retained =
                    RetainedMediaUpload(emptyList(), "album caption").apply {
                        draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
                        draftSendClearToken = app.captureDraftForSend("acct", group.groupIdHex)
                    }
                val admission =
                    runCatching {
                        controller.admitRetainedMedia("acct", emptyList(), retained, "caption-token")
                    }
                assertTrue(admission.exceptionOrNull() is MarmotKitException)
                assertTrue(controller.durableAcceptanceCallbacks.isEmpty())
                app.loadDraft("acct", group.groupIdHex)
                awaitUntil("reopened draft hydrated") { app.draftFor("acct", group.groupIdHex) == "album caption" }
                if (newerCaption != null) {
                    app.setDraft("acct", group.groupIdHex, TextFieldValue(newerCaption))
                    awaitUntil("newer edit saved") { engine.current?.content == newerCaption }
                }
                val hydration = app.inboundShareRevision
                engine.rejectStatusProbe = false
                controller.cancelCollection(operation.id)
                assertEquals(newerCaption, engine.current?.content)
                assertTrue(
                    engine.current
                        ?.mediaAttachments
                        .orEmpty()
                        .isEmpty(),
                )
                awaitUntil("reopened draft reflects accepted ownership") {
                    app.draftFor("acct", group.groupIdHex) == newerCaption
                }
                if (newerCaption == null) assertTrue(app.inboundShareRevision > hydration)
                assertNull(registry.operations.value[operation.id])
            } finally {
                registry.discard(operation.id)
                awaitAttachmentCollectionJournal()
                finishMediaFixture(controller, app)
                Dispatchers.resetMain()
            }
        }

    /** A collection whose sole uploading document and caption are still owned by the native draft. */
    private fun oneChunkWithStoredDraft(
        groupIdHex: String,
        file: SelectedMessageDraftAttachmentFfi,
        now: Long,
    ): AttachmentCollectionOperation {
        val item =
            CollectionItem(
                "item",
                "content://fixture/item",
                CollectionItemKind.DOCUMENT,
                CollectionItemState.UPLOADING,
                CollectionStoredDraft(file.id, 900L, file.mediaType),
            )
        val chunk = CollectionChunk("c0", 0, listOf(item.id), true, "caption-token", CollectionChunkState.UPLOADING)
        return AttachmentCollectionOperation("album-cancel", "acct", groupIdHex, listOf(item), listOf(chunk), now, now)
    }
}
