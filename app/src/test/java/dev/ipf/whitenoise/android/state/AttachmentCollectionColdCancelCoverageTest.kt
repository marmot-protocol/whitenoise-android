package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController.QueuedAttachmentSend
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.withTokenStatuses
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionColdCancelCoverageTest {
    @get:Rule val folder = TemporaryFolder()

    /** Checks that confirmed rejection after reload cancels the outstanding chunk and preserves prior acceptance. */
    @Test
    fun cancelDuringUploadSurvivesRestartAfterPartialAcceptance() {
        val restored = restoreCancelledCollection()
        val reconciled = restored.withTokenStatuses(mapOf(IN_FLIGHT to CollectionTokenStatus.NOT_ACCEPTED), RESOLVED_MS)

        assertTrue(restored.paused)
        assertEquals(CollectionChunkState.UPLOADING, restored.chunks[1].state)
        assertEquals(IN_FLIGHT, restored.chunks[1].clientToken)
        assertEquals(CollectionChunkState.CANCELLED, restored.chunks[2].state)
        assertEquals(CollectionChunkState.CANCELLED, reconciled.chunks[1].state)
        assertEquals(CollectionItemState.CANCELLED, reconciled.items[1].state)
        assertEquals(CollectionItemState.CANCELLED, reconciled.items[2].state)
        assertEquals(CollectionChunkState.ACCEPTED, reconciled.chunks[0].state)
        assertEquals(CollectionItemState.PUBLISHED, reconciled.items[0].state)
        assertNull(reconciled.nextChunk)
        assertTrue(restored.cancelRequested)
    }

    /** Checks that replay acknowledges the second accepted file and leaves the queued third item cancelled. */
    @Test
    fun lateAcceptanceAfterRestartStillPublishesTheInFlightItem() {
        val restored = restoreCancelledCollection()
        val reconciled = restored.withTokenStatuses(mapOf(IN_FLIGHT to CollectionTokenStatus.ACCEPTED), RESOLVED_MS)

        assertEquals(List(2) { CollectionChunkState.ACCEPTED }, reconciled.chunks.take(2).map { it.state })
        assertEquals(List(2) { CollectionItemState.PUBLISHED }, reconciled.items.take(2).map { it.state })
        assertEquals(CollectionItemState.CANCELLED, reconciled.items[2].state)
        assertNull(reconciled.nextChunk)
    }

    /** Checks that an unresolved or absent token answer leaves the persisted operation intact. */
    @Test
    fun unresolvedOrUnprobedTokenKeepsItsPausedOwner() {
        val restored = restoreCancelledCollection()
        assertTrue(restored.paused)
        assertEquals(IN_FLIGHT, restored.nextChunk?.clientToken)
        assertEquals(
            restored,
            restored.withTokenStatuses(mapOf(IN_FLIGHT to CollectionTokenStatus.UNRESOLVED), RESOLVED_MS),
        )
        assertEquals(restored, restored.withTokenStatuses(emptyMap(), RESOLVED_MS))
    }

    /** Checks that legacy records treat confirmed non-acceptance as an ordinary replan. */
    @Test
    fun legacyRecordWithoutCancellationIntentStillAllowsAReplan() {
        val legacy = JSONObject(encodeCollectionOperation(partlyAcceptedCollection(), withUris = true).decodeToString())
        legacy.remove("cancelRequested")
        val restored = decodeCollectionOperation(legacy.toString().encodeToByteArray())
        val reconciled = restored.withTokenStatuses(mapOf(IN_FLIGHT to CollectionTokenStatus.NOT_ACCEPTED), RESOLVED_MS)

        assertFalse(restored.cancelRequested)
        assertEquals(CollectionChunkState.PLANNED, reconciled.nextChunk?.state)
        assertNull(reconciled.nextChunk?.clientToken)
        assertEquals(CollectionItemState.QUEUED, reconciled.items[1].state)
    }

    /** Checks that Resume clears a rejected token after restore without requesting an upload or send. */
    @Test
    fun resumeOnlyReconcilesTheTokenOfACancelledCollection() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val triedToSend = AtomicBoolean(false)
            val controller =
                collectionLifecycleController(state, upload = { triedToSend.set(true) }, publish = {
                    triedToSend.set(true)
                })
            try {
                controller.retryMembers()
                val account = requireNotNull(controller.boundAccountRef)
                val group = controller.group.groupIdHex
                val now = System.currentTimeMillis()
                val queued = seedCollectionChunk(controller)
                val original = partlyAcceptedCollection(account, group, now)
                val before = original.withChunkToken(original.chunks[1].id, queued.tempId, now)
                val journal = AttachmentCollectionJournal(state.appContext.noBackupFilesDir)
                val registry = state.attachmentCollections
                assertTrue(journal.write(before.cancelUnaccepted(now)))
                state.restoreCollectionOperations(account, group, readable = { true }) {
                    CollectionTokenStatus.UNRESOLVED
                }
                val restored = registry.operations.value.getValue(before.id)
                assertEquals(CollectionOperationPhase.PAUSED, restored.phase)
                assertEquals(queued.tempId, restored.nextChunk?.clientToken)
                assertEquals(CollectionChunkState.ACCEPTED, restored.chunks[0].state)
                val sender =
                    ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { null }) {}
                var probes = 0
                sender.resumeCollection(before.id) {
                    probes += 1
                    CollectionTokenStatus.NOT_ACCEPTED
                }
                awaitUntil("resume releases its claim") {
                    claimCollectionResume(before.id).also { if (it) releaseCollectionResume(before.id) }
                }
                assertEquals(0, probes)
                assertEquals(CollectionOperationPhase.PAUSED, registry.operations.value[before.id]?.phase)
                assertEquals(
                    queued.tempId,
                    registry.operations.value[before.id]
                        ?.nextChunk
                        ?.clientToken,
                )
                assertEquals(MessageStatus.Pending, controller.optimisticMessages[queued.key]?.status)
                controller.optimisticMessages.remove(queued.key)
                sender.resumeCollection(before.id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("cancelled collection settles") { before.id !in registry.operations.value }
                assertFalse(triedToSend.get())
                assertNull(state.toast)
                awaitAttachmentCollectionJournal()
                assertTrue(journal.read(account, group).isEmpty())
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A failed Cancel write leaves the visible collection retryable until its cancellation can be recorded. */
    @Test
    fun cancelOnlyCompletesAfterTheJournalCanRecordIt() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val controller = collectionLifecycleController(state)
            try {
                controller.retryMembers()
                val account = requireNotNull(controller.boundAccountRef)
                val group = controller.group.groupIdHex
                val registry = state.attachmentCollections
                val operation = partlyAcceptedCollection(account, group, registry.now())
                val journal = AttachmentCollectionJournal(state.appContext.noBackupFilesDir)
                assertTrue(registry.start(operation))
                val record =
                    File(state.appContext.noBackupFilesDir, "attachment_collections")
                        .walkTopDown()
                        .single { it.name == "${journalHash(operation.id)}.json" }
                val blockedWrite = File(record.parentFile, "${record.name}.tmp")
                assertTrue(blockedWrite.mkdir())
                try {
                    controller.cancelCollection(operation.id)
                    assertEquals(operation, registry.operations.value[operation.id])
                    assertFalse(journal.read(account, group).single().cancelRequested)
                    assertEquals(AppText.Resource(R.string.share_import_storage), state.toast?.detail)
                } finally {
                    assertTrue(blockedWrite.delete())
                }

                controller.cancelCollection(operation.id)
                val saved = journal.read(account, group).single()
                assertTrue(saved.cancelRequested)
                assertTrue(
                    registry.operations.value
                        .getValue(operation.id)
                        .cancelRequested,
                )
                assertEquals(CollectionChunkState.ACCEPTED, saved.chunks[0].state)
                assertEquals(IN_FLIGHT, saved.nextChunk?.clientToken)
                assertEquals(CollectionChunkState.CANCELLED, saved.chunks[2].state)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A successful Cancel intercepts an upload that finishes before its first native send. */
    @Test
    fun uploadFinishedDuringCancelWaitsBeforeFirstAdmission() = uploadFinishingDuringCancel(cancelCanCommit = true)

    /** The same upload can finish when the pending cancellation cannot reach disk. */
    @Test
    fun failedCancelLetsTheSameUploadAdmit() = uploadFinishingDuringCancel(cancelCanCommit = false)

    /** Holds a real journal write while the previously started upload returns its references. */
    private fun uploadFinishingDuringCancel(cancelCanCommit: Boolean) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uploaded = CompletableDeferred<Unit>()
            val finishUpload = CompletableDeferred<Unit>()
            val admissions = AtomicInteger()
            val controller =
                collectionLifecycleController(state, upload = {
                    uploaded.complete(Unit)
                    finishUpload.await()
                }, publish = { admissions.incrementAndGet() })
            try {
                controller.retryMembers()
                val queued = seedCollectionChunk(controller)
                val operation = trackedChunk(state, controller, queued)
                val blockedWrite = if (cancelCanCommit) null else blockCollectionWrite(state, operation)
                val sending = async(start = CoroutineStart.UNDISPATCHED) { controller.uploadQueued(queued) }
                try {
                    uploaded.await()
                    val cancellation =
                        withBlockedCollectionJournal(folder.newFolder(), operation) {
                            val cancel =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    controller.cancelCollection(operation.id)
                                }
                            finishUpload.complete(Unit)
                            runCurrent()
                            assertFalse(cancel.isCompleted)
                            assertEquals(0, admissions.get())
                            cancel
                        }
                    cancellation.await()
                    sending.await()
                    assertEquals(if (cancelCanCommit) 0 else 1, admissions.get())
                    val expected = if (cancelCanCommit) null else AppText.Resource(R.string.share_import_storage)
                    assertEquals(expected, state.toast?.detail)
                } finally {
                    blockedWrite?.delete()
                    sending.cancel()
                }
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** The failed bubble's direct Retry waits for Cancel and leaves the original failed upload unsubmitted. */
    @Test
    fun bubbleRetryCannotRestartAChunkDuringPendingCancel() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uploadAttempts = AtomicInteger()
            val admissions = AtomicInteger()
            val controller =
                collectionLifecycleController(state, upload = {
                    if (uploadAttempts.incrementAndGet() == 1) error("first upload fails")
                }, publish = { admissions.incrementAndGet() })
            try {
                controller.retryMembers()
                val queued = seedCollectionChunk(controller)
                val operation = trackedChunk(state, controller, queued)
                controller.uploadQueued(queued)
                val failed = controller.optimisticMessages.getValue(queued.key)
                assertEquals(MessageStatus.Failed, failed.status)
                state.attachmentCollections.update(operation.id) {
                    it.withChunkState(
                        it.chunks[1].id,
                        CollectionChunkState.FAILED,
                        CollectionItemState.FAILED,
                        it.updatedAtMs,
                    )
                }

                val cancellations =
                    withBlockedCollectionJournal(folder.newFolder(), operation) {
                        val cancel =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                controller.cancelCollection(operation.id)
                            }
                        val retries =
                            List(2) {
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    controller.retryFailedSend(failed)
                                }
                            }
                        runCurrent()
                        val live =
                            state.attachmentCollections.operations.value
                                .getValue(operation.id)
                        assertEquals(CollectionChunkState.FAILED, live.chunks[1].state)
                        assertTrue(retries.none { it.isCompleted })
                        assertEquals(MessageStatus.Failed, controller.optimisticMessages[queued.key]?.status)
                        assertEquals(1, uploadAttempts.get())
                        listOf(cancel) + retries
                    }
                cancellations.forEach { it.await() }
                assertEquals(1, uploadAttempts.get())
                assertEquals(0, admissions.get())
                assertNull(controller.optimisticMessages[queued.key])
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** If Cancel cannot record its intent, the runner's waiting Retry still replans its same evicted row. */
    @Test
    fun evictedRetrySurvivesCancelJournalFailureDuringWithdrawal() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val controller = collectionLifecycleController(state, upload = { error("upload failed") })
            try {
                controller.retryMembers()
                val queued = seedCollectionChunk(controller)
                val operation = trackedChunk(state, controller, queued)
                controller.uploadQueued(queued)
                val failed = controller.optimisticMessages.getValue(queued.key)
                assertEquals(MessageStatus.Failed, failed.status)
                controller.retainedMediaUploads.remove(queued.key)
                val held = CompletableDeferred<Unit>()
                val groupLock =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        state.withGroupCommitLock(queued.account, controller.group.groupIdHex) { held.await() }
                    }
                val retry =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.retryFailedSend(failed, claimedCollectionId = operation.id)
                    }
                assertFalse(retry.isCompleted)
                val blockedWrite = blockCollectionWrite(state, operation)
                try {
                    val cancel =
                        withBlockedCollectionJournal(folder.newFolder(), operation) {
                            val cancelling =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    controller.cancelCollection(operation.id)
                                }
                            assertTrue(state.attachmentCollections.cancellations.isRecording(operation.id))
                            held.complete(Unit)
                            groupLock.await()
                            runCurrent()
                            assertFalse(retry.isCompleted)
                            assertEquals(failed, controller.optimisticMessages[queued.key])
                            cancelling
                        }
                    cancel.await()
                    retry.await()
                    val live =
                        state.attachmentCollections.operations.value
                            .getValue(operation.id)
                    assertFalse(live.cancelRequested)
                    assertEquals(CollectionChunkState.PLANNED, live.chunks[1].state)
                    assertNull(live.chunks[1].clientToken)
                    assertNull(controller.optimisticMessages[queued.key])
                } finally {
                    assertTrue(blockedWrite.delete())
                }
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Uses the controller's real optimistic row and retained media payload. */
    private suspend fun seedCollectionChunk(controller: ConversationController): QueuedAttachmentSend {
        val pick = PendingAttachment(byteArrayOf(7), "image/jpeg", "a.jpg")
        val presentation = "$COLLECTION_CHUNK_PRESENTATION_PREFIX$OPERATION:1"
        val candidate = controller.queueAttachments(listOf(pick), caption = null, presentationId = presentation)
        val queued = requireNotNull(candidate)
        val retained = requireNotNull(controller.retainedMediaUploads.get(queued.key))
        retained.draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
        return queued
    }

    /** Names the queued row in the partially accepted operation's durable token slot. */
    private fun trackedChunk(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        queued: ConversationController.QueuedAttachmentSend,
    ): AttachmentCollectionOperation {
        val now = state.attachmentCollections.now()
        val operation = partlyAcceptedCollection(queued.account, controller.group.groupIdHex, now)
        val chunkId = operation.chunks[1].id
        val tracked =
            operation
                .withChunkToken(chunkId, queued.tempId, now)
                .withChunkState(chunkId, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, now)
        assertTrue(state.attachmentCollections.start(tracked))
        return tracked
    }

    /** Refuses temp-file writes without removing the operation's last valid journal entry. */
    private fun blockCollectionWrite(
        state: WhiteNoiseAppState,
        operation: AttachmentCollectionOperation,
    ): File {
        val record =
            File(state.appContext.noBackupFilesDir, "attachment_collections")
                .walkTopDown()
                .single { it.name == "${journalHash(operation.id)}.json" }
        return File(record.parentFile, "${record.name}.tmp").also { assertTrue(it.mkdir()) }
    }

    /** A later queued journal snapshot cannot restore a collection after Cancel commits. */
    @Test
    fun cancelWaitsForJournalAndSupersedesAnOlderSnapshot() =
        runTest {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockingJournal =
                AttachmentCollectionJournal(
                    folder.newFolder(),
                    clock = { RESOLVED_MS },
                    readFileBytes = {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        it.readBytes()
                    },
                )
            val operation = partlyAcceptedCollection()
            val journal = AttachmentCollectionJournal(folder.newFolder(), clock = { RESOLVED_MS })
            val registry = AttachmentCollectionRegistry(journal) { RESOLVED_MS }
            assertTrue(blockingJournal.write(operation))
            assertTrue(registry.start(operation))
            val blockingRegistry = AttachmentCollectionRegistry(blockingJournal)
            val blocker = async(Dispatchers.IO) { blockingRegistry.journaledFor(ACCOUNT, GROUP) }
            val (cancellation, staleWrite) =
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val waiting =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            registry.cancellations.record(operation.id)
                        }
                    assertFalse(waiting.isCompleted)
                    assertEquals(operation, registry.operations.value[operation.id])
                    assertFalse(journal.read(ACCOUNT, GROUP).single().cancelRequested)
                    val queued =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            registry.updateDurably(operation.id) { it.copy(updatedAtMs = CANCELLED_MS) }
                        }
                    waiting to queued
                } finally {
                    release.countDown()
                }
            blocker.await()
            val recorded = requireNotNull(cancellation.await().getOrThrow())
            assertTrue(recorded.after.cancelRequested)
            assertNull(staleWrite.await())
            awaitAttachmentCollectionJournal()
            val sameRecord = journal.read(ACCOUNT, GROUP).single()
            assertTrue(sameRecord.cancelRequested)
            assertEquals(CollectionChunkState.CANCELLED, sameRecord.chunks[2].state)
        }

    /** Applies the Cancel transition and reloads the operation with a fresh journal instance. */
    private fun restoreCancelledCollection(): AttachmentCollectionOperation {
        val journal = AttachmentCollectionJournal(folder.root, clock = { RESOLVED_MS })
        assertTrue(journal.write(partlyAcceptedCollection().cancelUnaccepted(CANCELLED_MS)))
        return AttachmentCollectionJournal(folder.root, clock = { RESOLVED_MS }).read(ACCOUNT, GROUP).single()
    }

    /** Creates three independent document chunks for controlled acceptance, an upload in flight, and waiting work. */
    private fun partlyAcceptedCollection(
        account: String = ACCOUNT,
        group: String = GROUP,
        now: Long = 1L,
    ): AttachmentCollectionOperation {
        val picks = List(3) { PlannedCollectionItem("file-$it", CollectionItemKind.DOCUMENT, 1L) }
        val chunks = planAttachmentChunks(OPERATION, picks)
        return AttachmentCollectionOperation(
            id = OPERATION,
            accountRef = account,
            groupIdHex = group,
            items = picks.map { CollectionItem(it.id, "content://test/${it.id}", it.kind) },
            chunks = chunks,
            createdAtMs = now,
            updatedAtMs = now,
        ).withChunkState(chunks[0].id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
            .withChunkToken(chunks[1].id, IN_FLIGHT, now)
            .withChunkState(chunks[1].id, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, now)
    }

    private companion object {
        const val OPERATION = "operation"
        const val ACCOUNT = "acct"
        const val GROUP = "group"
        const val IN_FLIGHT = "token-in-flight"
        const val CANCELLED_MS = 3L
        const val RESOLVED_MS = 4L
    }
}

/** Places one unrelated real journal read ahead of [block]'s asynchronous writes on the process-wide queue. */
internal suspend fun <T> withBlockedCollectionJournal(
    directory: File,
    operation: AttachmentCollectionOperation,
    block: suspend () -> T,
): T =
    coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val journal =
            AttachmentCollectionJournal(
                directory,
                clock = { operation.updatedAtMs },
                readFileBytes = {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                    it.readBytes()
                },
            )
        assertTrue(journal.write(operation))
        val blocker =
            async(Dispatchers.IO) {
                AttachmentCollectionRegistry(journal).journaledFor(operation.accountRef, operation.groupIdHex)
            }
        try {
            entered.await()
            block()
        } finally {
            release.countDown()
            blocker.await()
        }
    }
