package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteFailureCategory
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationKind
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationOutcome
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteRetryState
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageActionItem
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.discardPausedCollection
import dev.ipf.whitenoise.android.ui.conversation.executeBatchDelete
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private typealias ResumeScenario = suspend TestScope.(RaceFixture, ConversationMediaSender, TimelineMessage) -> Unit

/** A failed timeline row can survive both its upload and the token it started with. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionResumeRaceTest {
    /** Delete joins the commit queue behind the caption move, before either can cancel the failed row. */
    @Test
    fun deleteBehindHandoverNeverUploadsTheDiscardedFile() =
        withPausedFiles { fixture, sender, failed ->
            val server = fixture.server
            server.rejects.clear()
            val previous = server.attempts.toList()
            fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("the handover to the first document") { fixture.operation?.captionHandover != null }
                settleSend()
                val delete = launch(start = CoroutineStart.UNDISPATCHED) { sender.controller.discardFailedSend(failed) }
                assertTrue(delete.isActive)
            }
            awaitUntil("the remaining send to settle") { fixture.operation == null }
            assertEquals(previous + "note-1.txt", server.attempts.toList())
            assertEquals(listOf<String?>(CAPTION), server.publishes)
        }

    /** Batch Delete captures both targets while its first deletion waits behind a handover. */
    @Test
    fun batchDeleteKeepsTheSecondTargetWhileItsTokenIsWithdrawn() =
        withPausedFiles { fixture, sender, failed ->
            val controller = sender.controller
            val attachment = PendingAttachment(byteArrayOf(1), "text/plain", "earlier.txt")
            val earlier = requireNotNull(controller.queueAttachments(listOf(attachment), null))
            val messages = controller.optimisticMessages
            val first = requireNotNull(messages[earlier.key]).copy(status = MessageStatus.Failed)
            messages[earlier.key] = first
            val id = requireNotNull(fixture.operation).id
            fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                sender.resumeCollection(id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("pending handover") { fixture.operation?.captionHandover != null }
                settleSend()
                controller.submitBatchDelete(listOf(first.deleteAttempt(), failed.deleteAttempt()), null) {}
                testScheduler.runCurrent()
                assertTrue(controller.batchDeletePresentation.inFlight.value)
            }
            awaitUntil("batch complete") { !controller.batchDeletePresentation.inFlight.value }
            assertEquals(null, controller.batchDeletePresentation.retryState.value)
            awaitUntil("first upload failed again") { fixture.chunkState(0) == CollectionChunkState.FAILED }
            awaitAttachmentCollectionJournal()
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val saved = journal.read(fixture.account, fixture.group).single { it.id == id }
            assertEquals(CollectionChunkState.SKIPPED, saved.chunks.last().state)
            fixture.state.switchMediaSessionForTest("another")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused after batch") { fixture.operation?.paused == true }
            fixture.server.rejects.clear()
            val fresh = fixture.server.openController(fixture.state)
            try {
                fresh.retryMembers()
                val state = fixture.state
                val resumed = ConversationMediaSender(state, fresh, state.appContext, fileBackedLimits = { null }) {}
                resumed.resumeCollection(id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("remaining file sent") { fixture.operation == null }
                assertEquals(listOf("note-1.txt"), fixture.server.uploads)
            } finally {
                fresh.onCleared()
            }
        }

    /** A later file can finish under a new token while the batch is busy with an earlier selection. */
    @Test
    fun batchCannotClaimDeletionAfterTheReplacementUploadWasAccepted() =
        withPausedFiles { fixture, sender, failed ->
            val controller = sender.controller
            val file = PendingAttachment(byteArrayOf(1), "text/plain", "earlier.txt")
            val earlier = requireNotNull(controller.queueAttachments(listOf(file), null))
            val messages = controller.optimisticMessages
            val first = requireNotNull(messages[earlier.key]).copy(status = MessageStatus.Failed)
            messages[earlier.key] = first
            val attempts = listOf(first, failed).map { controller.captureBatchTarget(it.deleteAttempt()) }
            controller.prepareBatchDelete(attempts)
            val id = requireNotNull(fixture.operation).id
            val result =
                executeBatchDelete(
                    attempts,
                    deleteForEveryone = { record ->
                        if (record == first.record) {
                            fixture.server.rejects.clear()
                            sender.resumeCollection(id) { CollectionTokenStatus.NOT_ACCEPTED }
                            awaitUntil("replacement uploads accepted") { fixture.operation == null }
                        }
                        val target = attempts.single { it.selection.record == record }.collectionTarget
                        controller.commitPreparedBatchDelete(record, collectionTarget = target)
                    },
                    hideLocally = { error("unexpected local hide") },
                )
            assertEquals(listOf("note-1.txt", "note-2.txt"), fixture.server.uploads)
            assertEquals(listOf(attempts.last()), result.failedAttempts)
        }

    /** Retrying an interrupted batch must still skip the original file after caption handover. */
    @Test
    fun interruptedBatchCanRetryAfterTheRowIsWithdrawn() =
        withPausedFiles { fixture, sender, failed ->
            val controller = sender.controller
            val pinned = controller.captureBatchTarget(failed.deleteAttempt())
            val failure = BatchDeleteOperationOutcome(pinned, BatchDeleteFailureCategory.ResourceBusy)
            val retry = BatchDeleteRetryState(listOf(pinned), listOf(failure))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.server.onAttempt = { name ->
                if (name == "note-1.txt") {
                    started.complete(Unit)
                    release.await()
                }
            }
            sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
            try {
                awaitUntil("first upload after handover") { started.isCompleted }
                assertFalse(failed.id in controller.optimisticMessages)
                val target = requireNotNull(pinned.collectionTarget)
                val refused = controller.cancelOptimisticSendResult(failed.record, capturedTarget = target) { false }
                assertTrue(refused.isFailure)
                assertEquals(CollectionChunkState.PLANNED, fixture.chunkState(1))
                controller.submitBatchDelete(retry.failedAttempts, retry) {}
                awaitUntil("batch retry complete") { !controller.batchDeletePresentation.inFlight.value }
                assertEquals(CollectionChunkState.SKIPPED, fixture.chunkState(1))
                assertEquals(null, controller.batchDeletePresentation.retryState.value)
            } finally {
                release.complete(Unit)
            }
            awaitUntil("resumed upload settled") { fixture.chunkState(0) == CollectionChunkState.FAILED }
        }

    /** A Delete that actually stopped the last transfer must still succeed after its operation is removed. */
    @Test
    fun deleteSucceedsWhenItStopsTheLastTransferBeforeTakingTheLock() = checkLastTransfer(replaced = false)

    /** A cancellation receipt for the old transfer does not prove its replacement was stopped. */
    @Test
    fun deleteFailsWhenTheStoppedTransferWasAlreadyReplaced() = checkLastTransfer(replaced = true)

    /** Both callers saw the same failed row before either could remove the final chunk. */
    @Test
    fun overlappingDiscardsBothSucceedForTheLastFailedFile() =
        withRaceServer { fixture ->
            val controller = fixture.controller
            fixture.server.rejects += "note-2.txt"
            fixture.send(fixture.filesOnDisk(2))
            awaitUntil("second document failed") { fixture.failedMessage(1) != null }
            val failed = requireNotNull(fixture.failedMessage(1))
            val deletes =
                fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                    List(2) {
                        async(start = CoroutineStart.UNDISPATCHED) {
                            controller.cancelOptimisticSendResult(failed.record)
                        }.also { assertTrue(it.isActive) }
                    }
                }
            deletes.forEach { assertTrue(it.await().isSuccess) }
            assertTrue(fixture.operation == null)
            assertEquals(listOf("note-1.txt"), fixture.server.uploads)
        }

    /** Cancel sending gets the lock first, while the upload is still held outside it. */
    @Test
    fun deleteRecognizesTheOriginalCancelledTokenBeforeTheRunnerRetiresIt() =
        withRaceServer { fixture ->
            val held = CompletableDeferred<Unit>()
            val controller = fixture.controller
            fixture.server.onAttempt = { if (it == "note-2.txt") held.await() }
            fixture.send(fixture.filesOnDisk(2))
            awaitUntil("last upload") { fixture.server.attempts.size == 2 }
            val op = requireNotNull(fixture.operation)
            val token = requireNotNull(op.chunks.last().clientToken)
            val row = controller.optimisticMessages.getValue("msg:$token")
            val retained = requireNotNull(controller.retainedMediaUploads.get(row.id))
            try {
                val waiting =
                    fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                        assertEquals(CollectionChunkState.UPLOADING, fixture.chunkState(1))
                        assertEquals(token, requireNotNull(fixture.operation).chunks.last().clientToken)
                        launch(start = CoroutineStart.UNDISPATCHED) { controller.cancelCollection(op.id) }
                        awaitUntil("Cancel sending to stop the original transfer") {
                            retained.isTransferCancelRequested ||
                                controller.optimisticSendPhases[row.id] == OptimisticSendPhase.CANCELLED
                        }
                        async(start = CoroutineStart.UNDISPATCHED) {
                            controller.cancelOptimisticSendResult(row.record)
                        }
                    }
                val result = waiting.await()
                assertFalse(row.id in controller.optimisticMessages)
                assertTrue(result.isSuccess)
                assertEquals(listOf("note-1.txt"), fixture.server.uploads)
            } finally {
                held.complete(Unit)
            }
            awaitUntil("cancel settled") { fixture.operation == null }
        }

    /** Discard alone withdraws both failed rows, so stale Retry taps cannot become standalone sends. */
    @Test
    fun panelDiscardWithdrawsEveryPausedFailedRowBeforeRetry() =
        withRaceServer { fixture ->
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("two failed rows") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val rows = List(2) { requireNotNull(fixture.failedMessage(it)) }
            fixture.state.switchMediaSessionForTest("other-account")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused") { fixture.operation?.paused == true }
            fixture.controller.discardPausedCollection(requireNotNull(fixture.operation).id)
            fixture.server.rejects.clear()
            rows.forEach { fixture.controller.retryFailedSend(it) }
            assertTrue(rows.none { it.id in fixture.controller.optimisticMessages })
            assertTrue(fixture.operation == null)
            assertEquals(listOf("note-3.txt"), fixture.server.uploads)
        }

    /** Losing the admission result makes even a Failed row unsafe to withdraw without checking MDK. */
    @Test
    fun pausedDiscardRechecksInterruptedPublicationEvenAfterCacheEviction() =
        withRaceServer { fixture ->
            fixture.server.onPublish = { error("admission result unavailable") }
            fixture.send(fixture.filesOnDisk(2))
            awaitUntil("both publications interrupted") { fixture.operation?.failedChunks?.size == 2 }
            val rows = List(2) { requireNotNull(fixture.failedMessage(it)) }
            fixture.state.switchMediaSessionForTest("other-account")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused") { fixture.operation?.paused == true }
            val op = requireNotNull(fixture.operation)
            val controller = fixture.controller
            assertTrue(controller.retainedMediaUploads.get(rows.first().id)?.admissionDispatched == true)
            rows.forEach { controller.retainedMediaUploads.remove(it.id) }
            val probes = mutableListOf<String>()
            controller.discardPausedCollection(op.id) { token ->
                probes += token
                when (token) {
                    op.chunks.first().clientToken -> CollectionTokenStatus.ACCEPTED
                    else -> CollectionTokenStatus.UNRESOLVED
                }
            }
            assertEquals(op.chunks.map { it.clientToken }, probes)
            val reopened = fixture.server.openController(fixture.state)
            try {
                reopened.retryMembers()
                val state = fixture.state
                val sender = ConversationMediaSender(state, reopened, state.appContext, fileBackedLimits = { null }) {}
                sender.resumeCollection(op.id) { token ->
                    probes += token
                    CollectionTokenStatus.UNRESOLVED
                }
                awaitUntil("resume checked the remaining row") { !collectionResumeInProgress(op.id) }
                assertEquals(op.chunks.last().clientToken, probes.drop(2).single())
                assertEquals(CollectionChunkState.ACCEPTED, fixture.chunkState(0))
                assertTrue(fixture.operation?.paused == true)
                assertTrue(rows.first().id !in reopened.optimisticMessages)
                assertTrue(rows.last().id in reopened.optimisticMessages)
                assertEquals(op.chunks.last().clientToken, requireNotNull(fixture.operation).chunks.last().clientToken)
                reopened.discardPausedCollection(op.id) { CollectionTokenStatus.NOT_ACCEPTED }
                assertTrue(fixture.operation == null)
                assertEquals(2, fixture.server.attempts.size)
            } finally {
                reopened.onCleared()
            }
        }

    /** A row Retry must not replan a publish with a fresh token when the original bytes were evicted. */
    @Test
    fun retryOfEvictedPublicationWaitsForTheOriginalToken() {
        val native =
            nativeBoundary { method, _ ->
                when (method) {
                    "localSendStatus" -> LocalSendStatusFfi.Completed(pendingLocalSend(listOf("confirmed")))
                    else -> error("unexpected call: $method")
                }
            }
        withRaceServer(native) { fixture ->
            fixture.server.onPublish = { error("publish result lost") }
            fixture.send(fixture.filesOnDisk(2))
            awaitUntil("failed rows") { fixture.operation?.failedChunks?.size == 2 }
            val row = requireNotNull(fixture.failedMessage(0))
            fixture.controller.retainedMediaUploads.remove(row.id)
            fixture.controller.retryFailedSend(row)
            awaitUntil("settled or retried") {
                fixture.chunkState(0) == CollectionChunkState.ACCEPTED || fixture.server.attempts.size > 2
            }
            assertEquals(CollectionChunkState.ACCEPTED, fixture.chunkState(0))
            assertEquals(2, fixture.server.attempts.size)
            assertTrue(row.id !in fixture.controller.optimisticMessages)
        }
    }

    /** A failed-looking bubble can still have an unresolved or accepted native send. */
    @Test
    fun panelDiscardLeavesNativeAndUnknownRowsUnderTheirOriginalOwner() =
        withRaceServer { fixture ->
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("two failed rows") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val rows = List(2) { requireNotNull(fixture.failedMessage(it)) }
            fixture.state.switchMediaSessionForTest("other-account")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused") { fixture.operation?.paused == true }
            val op = requireNotNull(fixture.operation)
            val phases = fixture.controller.optimisticSendPhases
            phases[rows.first().id] = OptimisticSendPhase.ACCEPTED_PENDING
            phases[rows.last().id] = OptimisticSendPhase.ACCEPTANCE_UNKNOWN
            fixture.controller.discardPausedCollection(op.id)
            assertEquals(op, fixture.operation)
            assertTrue(rows.all { it.id in fixture.controller.optimisticMessages })
            assertEquals(listOf("note-3.txt"), fixture.server.uploads)
        }

    /** The panel can discard a paused collection while two row actions are waiting for the same lock. */
    @Test
    fun pausedPanelDiscardPreservesTheOutcomeForOverlappingDeletes() =
        withPausedFiles { fixture, sender, failed ->
            val op = requireNotNull(fixture.operation)
            val deletes =
                fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                    val waiting =
                        List(2) {
                            async(start = CoroutineStart.UNDISPATCHED) {
                                sender.controller.cancelOptimisticSendResult(failed.record)
                            }.also { assertTrue(it.isActive) }
                        }
                    fixture.registry.discard(op.id)
                    assertTrue(fixture.operation == null)
                    waiting
                }
            deletes.forEach { assertTrue(it.await().isSuccess) }
            assertTrue(fixture.server.uploads.isEmpty())
        }

    /** Cancel sending lets the runner retire the file before the individual Delete gets the lock. */
    @Test
    fun deleteSucceedsWhenCancelSendingSettlesTheLastTransfer() = checkLastTransfer(replaced = false, cancelAll = true)

    /** Hold the lock until the old transfer sees cancellation and releases its row. */
    private fun checkLastTransfer(
        replaced: Boolean,
        cancelAll: Boolean = false,
    ) = withRaceServer { fixture ->
        val controller = fixture.controller
        val held = CompletableDeferred<Unit>()
        fixture.server.rejects += "note-2.txt"
        fixture.server.onAttempt = { if (it == "note-2.txt") held.await() }
        fixture.send(fixture.filesOnDisk(2))
        awaitUntil("last upload") { fixture.server.attempts.size == 2 }
        val operation = requireNotNull(fixture.operation)
        val last = operation.chunks.last()
        val token = requireNotNull(last.clientToken)
        val row = controller.optimisticMessages.getValue("msg:$token")
        val result =
            fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                val deletion =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.cancelOptimisticSendResult(row.record)
                    }
                assertTrue(deletion.isActive)
                if (cancelAll) {
                    launch(start = CoroutineStart.UNDISPATCHED) { controller.cancelCollection(operation.id) }
                    awaitUntil("Cancel to reach the journal") { fixture.operation?.cancelRequested == true }
                }
                if (replaced) {
                    fixture.registry.update(operation.id) {
                        it
                            .withChunkToken(last.id, "replacement", fixture.registry.now())
                            .withChunkState(
                                last.id,
                                CollectionChunkState.ACCEPTED,
                                CollectionItemState.PUBLISHED,
                                fixture.registry.now(),
                            )
                    }
                }
                held.complete(Unit)
                awaitUntil("old transfer stopped") { row.id !in controller.optimisticMessages }
                awaitUntil("cancel settled before lock") { fixture.operation == null }
                deletion
            }
        assertEquals(!replaced, result.await().isSuccess)
        assertEquals(listOf("note-1.txt"), fixture.server.uploads)
    }

    /** Build a selection from the failed bubble that the user saw. */
    private fun TimelineMessage.deleteAttempt(): BatchDeleteAttempt {
        val action =
            BatchMessageActionItem(record.messageIdHex, record.sender, "me", null, null, canDeleteForEveryone = true)
        val selection = BatchMessageSelection(action, record, status = status, timelineOrder = timelineOrder)
        return BatchDeleteAttempt(selection, BatchDeleteOperationKind.DeleteForEveryone)
    }

    /** The live collection owns the draft even when its carrier's bytes have already been evicted. */
    @Test
    fun evictionBeforeResumePreservesCaptionAndClearsItsDraft() =
        withPausedFiles { fixture, sender, failed ->
            sender.controller.retainedMediaUploads.remove(failed.id)
            fixture.server.rejects.clear()
            sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("both documents sent") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
            assertEquals(null, fixture.state.draftFor(fixture.account, fixture.group))
        }

    /** An edit made after Resume must not replace the old caption or be consumed with it. */
    @Test
    fun removingTheUploadDuringResumePreservesTheNewDraft() =
        withPausedFiles { fixture, sender, failed ->
            fixture.server.rejects.clear()
            sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
            sender.controller.retainedMediaUploads.remove(failed.id)
            fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue("new text"))
            awaitUntil("both documents sent") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
            assertEquals("new text", fixture.state.draftFor(fixture.account, fixture.group))
        }

    /** Fail both uploads and switch away and back, leaving the caption on the second failed row. */
    private fun withPausedFiles(block: ResumeScenario) =
        withRaceServer { fixture ->
            val state = fixture.state
            state.setDraft(fixture.account, fixture.group, TextFieldValue(CAPTION))
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(2), CAPTION)
            awaitUntil("both files failed") { fixture.operation?.failedChunks?.size == 2 }
            state.switchMediaSessionForTest("other-account")
            state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused") { fixture.operation?.paused == true }
            val journal = encodeCollectionOperation(requireNotNull(fixture.operation), withUris = true)
            assertFalse(journal.decodeToString().contains(CAPTION))
            val reopened = fixture.server.openController(state)
            try {
                reopened.retryMembers()
                val sender = ConversationMediaSender(state, reopened, state.appContext, fileBackedLimits = { null }) {}
                assertEquals(CAPTION, state.draftFor(fixture.account, fixture.group))
                block(fixture, sender, requireNotNull(fixture.failedMessage(1)))
            } finally {
                reopened.onCleared()
            }
        }

    private companion object {
        const val CAPTION = "invoice for April"
    }
}
