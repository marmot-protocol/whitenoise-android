package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionSender
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.collectionChunkKey
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.retryCollectionChunk
import dev.ipf.whitenoise.android.ui.conversation.retryFailedCollectionChunks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a person does while the runner of a multi-file send is between two steps (#6519): a Retry while the caption
 * changes files or picks another file, a discard right after a failure or during a retry, a Retry and a delete on a
 * paused send, and a file that fails before it is queued twice in a row. Each drives the shipping sender
 * and controller with a scripted server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionFailureRaceTest {
    /**
     * The caption's file fails, and Retry failed is tapped while the caption is being moved to the next file. The
     * retried file keeps the caption, and the next file is not sent ahead of it from the plan read before the wait.
     */
    @Test
    fun aRetryDuringTheCaptionHandoverKeepsTheCaptionWithTheFirstFileSent() =
        withRaceServer { fixture ->
            val release = CompletableDeferred<Unit>()
            val locked = AtomicBoolean()
            fixture.server.rejects += "note-1.txt"
            fixture.server.onAttempt = { name ->
                if (name == "note-1.txt" && locked.compareAndSet(false, true)) {
                    launch { fixture.state.withGroupCommitLock(fixture.account, fixture.group) { release.await() } }
                }
            }
            fixture.send(fixture.filesOnDisk(3), caption = CAPTION)
            awaitUntil("the caption's file to be set aside") { fixture.operation?.failedChunks?.size == 1 }
            settleSend()
            assertEquals("the handover waits for the commit lock", 1, fixture.server.attempts.size)
            fixture.server.rejects.clear()
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            release.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals("the first file MDK accepts carries the caption", CAPTION, fixture.server.publishes.first())
            assertEquals(listOf(CAPTION, null, null), fixture.server.publishes)
            assertEquals(listOf("note-1.txt", "note-2.txt", "note-3.txt"), fixture.server.uploads)
        }

    /**
     * Retry failed overtakes the caption's handover, which is refused, and the retried file then fails again. The
     * refused handover stopped nothing, so the file is set aside like any failed file, the caption goes with the next
     * file sent, and the file is sent by a later Retry.
     */
    @Test
    fun aFileRetriedPastARefusedHandoverIsSetAsideAgainWhenItFailsAgain() =
        withRaceServer { fixture ->
            val release = CompletableDeferred<Unit>()
            val locked = AtomicBoolean()
            fixture.server.rejects += "note-1.txt"
            fixture.server.onAttempt = { name ->
                if (name == "note-1.txt" && locked.compareAndSet(false, true)) {
                    launch { fixture.state.withGroupCommitLock(fixture.account, fixture.group) { release.await() } }
                }
            }
            fixture.send(fixture.filesOnDisk(3), caption = CAPTION)
            awaitUntil("the caption's file to be set aside") { fixture.operation?.failedChunks?.size == 1 }
            settleSend()
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            release.complete(Unit)
            awaitUntil("the other two files to be sent") { fixture.server.publishes.size == 2 }
            settleSend()
            assertEquals("the first file was tried again", 2, fixture.server.attempts.count { it == "note-1.txt" })
            assertEquals("the file that failed again is set aside", CollectionChunkState.FAILED, fixture.chunkState(0))
            assertEquals("the caption goes with the next file sent", listOf(CAPTION, null), fixture.server.publishes)
            fixture.server.rejects.clear()
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null, null), fixture.server.publishes)
            assertEquals(listOf("note-2.txt", "note-3.txt", "note-1.txt"), fixture.server.uploads)
        }

    /**
     * The caption has moved from the first file to the second, and the second fails too. Retry is tapped on the first
     * file while the caption's move to the third waits for the commit lock. The first file is now the next one sent,
     * so it takes the caption, and no file goes out ahead of the caption.
     */
    @Test
    fun aRetryThatChangesWhereTheCaptionGoesStillSendsItWithTheFirstFile() =
        withRaceServer { fixture ->
            val release = CompletableDeferred<Unit>()
            val locked = AtomicBoolean()
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.server.onAttempt = { name ->
                if (name == "note-2.txt" && locked.compareAndSet(false, true)) {
                    launch { fixture.state.withGroupCommitLock(fixture.account, fixture.group) { release.await() } }
                }
            }
            fixture.send(fixture.filesOnDisk(3), caption = CAPTION)
            awaitUntil("the first two files to be set aside") { fixture.operation?.failedChunks?.size == 2 }
            settleSend()
            val operation = requireNotNull(fixture.operation)
            assertEquals("the caption waits on the second file", listOf(false, true, false), fixture.captionFlags())
            assertEquals("the third file waits for the handover", 2, fixture.server.attempts.size)
            fixture.server.rejects.clear()
            fixture.controller.retryCollectionChunk(operation.id, operation.chunks.first().id)
            release.complete(Unit)
            awaitUntil("the first and third files to be sent") { fixture.server.publishes.size == 2 }
            assertEquals("the first file MDK accepts carries the caption", CAPTION, fixture.server.publishes.first())
            assertEquals(listOf("note-1.txt", "note-3.txt"), fixture.server.uploads)
            awaitUntil("the send to wait on the second file") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            fixture.controller.retryFailedCollectionChunks(operation.id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null, null), fixture.server.publishes)
        }

    /**
     * The caption's file fails before it is queued, twice, with Retry failed in between. Each time the caption moves
     * to the next file, so that file never goes out without it. A file fails before it is queued here because the
     * journal cannot record its message, which also fails the second file until storage works again.
     */
    @Test
    fun theCaptionMovesOnEachTimeItsFileFailsBeforeItIsQueued() =
        withRaceServer { fixture ->
            val files = fixture.filesOnDisk(2)
            val planned = files.indices.map { PlannedCollectionItem("d$it", CollectionItemKind.DOCUMENT, 64L) }
            val items = planned.zip(files) { item, file -> CollectionItem(item.id, file.first.toString(), item.kind) }
            val now = fixture.registry.now()
            val operation =
                AttachmentCollectionOperation(
                    id = "twice",
                    accountRef = fixture.account,
                    groupIdHex = fixture.group,
                    items = items,
                    chunks = planAttachmentChunks("twice", planned),
                    createdAtMs = now,
                    updatedAtMs = now,
                )
            assertTrue(fixture.registry.start(operation))
            awaitAttachmentCollectionJournal()
            val records = File(fixture.state.appContext.noBackupFilesDir, "attachment_collections")
            val journal = records.walkTopDown().single { it.isFile }
            // Atomic writes use this temporary path. A directory there refuses writes regardless of Unix uid.
            val blockedWrite = File(journal.parentFile, "${journal.name}.tmp")
            assertTrue(blockedWrite.mkdir())
            val epoch = fixture.state.mediaUploadSessionEpoch()
            val bytes = files.toMap()
            val run =
                CollectionRun(operation.id, fixture.account, fixture.group, epoch, CAPTION, preparedDocuments = bytes)
            val runner = launch { AttachmentCollectionSender { fixture.sender }.drive(run, null) }
            val bothFailedUnqueued = {
                val chunks = fixture.operation?.chunks.orEmpty()
                chunks.all { it.state == CollectionChunkState.FAILED && it.clientToken == null }
            }
            try {
                awaitUntil("both files to fail before they are queued") { bothFailedUnqueued() }
                assertEquals("the caption moved to the second file", listOf(false, true), fixture.captionFlags())
                fixture.controller.retryFailedCollectionChunks(operation.id)
                awaitUntil("both files to fail again") { bothFailedUnqueued() }
                assertEquals("the caption moved to the second file again", listOf(false, true), fixture.captionFlags())
                assertTrue(blockedWrite.delete())
                val second = requireNotNull(fixture.operation).chunks[1]
                fixture.controller.retryCollectionChunk(operation.id, second.id)
                awaitUntil("the second file to be sent") { fixture.server.publishes.size == 1 }
                assertEquals("the first file sent has the caption", listOf<String?>(CAPTION), fixture.server.publishes)
                awaitUntil("the send to wait on the first file") {
                    fixture.operation?.phase == CollectionOperationPhase.BLOCKED
                }
                fixture.controller.retryFailedCollectionChunks(operation.id)
                awaitUntil("the send to finish") { fixture.operation == null }
                assertEquals(listOf(CAPTION, null), fixture.server.publishes)
            } finally {
                blockedWrite.delete()
                runner.cancel()
            }
        }

    /**
     * A failed message is discarded in the moment after its failure, while its file still counts as uploading. The
     * file is skipped in the same step and the skip is on disk when the discard returns, so no restart resumes it.
     */
    @Test
    fun aFileDiscardedRightAfterItFailedIsSkippedAtOnce() =
        withRaceServer { fixture ->
            val reached = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects += "note-2.txt"
            fixture.server.onAttempt = { name ->
                if (name == "note-2.txt") reached.await()
                if (name == "note-3.txt") held.await()
            }
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the second file to be uploading") { "note-2.txt" in fixture.server.attempts }
            reached.complete(Unit)
            awaitWithinTheMoment("the second file to fail") { fixture.failedMessage(1) != null }
            val second = { requireNotNull(fixture.operation).chunks[1] }
            assertEquals("the failure is not settled yet", CollectionChunkState.UPLOADING, second().state)
            val failed = requireNotNull(fixture.failedMessage(1))
            val discard = launch { fixture.controller.discardFailedSend(failed) }
            awaitWithinTheMoment("the message to be withdrawn") { failed.id !in fixture.controller.optimisticMessages }
            assertEquals("the discard skips the file in the same step", CollectionChunkState.SKIPPED, second().state)
            discard.join()
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val journaled = journal.read(fixture.account, fixture.group).single()
            assertEquals("a restart finds nothing to resume", CollectionChunkState.SKIPPED, journaled.chunks[1].state)
            held.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf("note-1.txt", "note-3.txt"), fixture.server.uploads)
            assertEquals(3, fixture.server.attempts.size)
        }

    /**
     * Two files failed and are retried, and the first one's message is deleted while its retry is still uploading.
     * The file is skipped in the same step and the skip is on disk when the delete returns, so a restart finds
     * nothing of it to send again.
     */
    @Test
    fun aRetriedFileDeletedWhileItUploadsIsSkippedBeforeTheDeleteReturns() =
        withRaceServer { fixture ->
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the send to wait on its failed files") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            val operation = requireNotNull(fixture.operation)
            fixture.server.rejects.clear()
            fixture.server.onAttempt = { name -> if (name == "note-1.txt") held.await() }
            fixture.controller.retryFailedCollectionChunks(operation.id)
            awaitUntil("the first file to be uploading again") { fixture.server.attempts.size == 4 }
            assertEquals(CollectionChunkState.UPLOADING, fixture.chunkState(0))
            val token = requireNotNull(operation.chunks.first().clientToken)
            val uploading = fixture.controller.optimisticMessages.getValue(collectionChunkKey(token))
            val delete = launch { fixture.controller.discardFailedSend(uploading) }
            awaitWithinTheMoment("the message to be withdrawn") {
                uploading.id !in fixture.controller.optimisticMessages
            }
            assertEquals("the delete skips the file at once", CollectionChunkState.SKIPPED, fixture.chunkState(0))
            delete.join()
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val journaled = journal.read(fixture.account, fixture.group).single()
            assertEquals("a restart finds nothing to resume", CollectionChunkState.SKIPPED, journaled.chunks[0].state)
            held.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals("the deleted file is never sent", 2, fixture.server.publishes.size)
            assertEquals(5, fixture.server.attempts.size)
        }

    /**
     * On a paused send a Retry only puts the file back in the queue, and Resume sends it. Deleting that message while
     * its upload runs starts no other upload beside it, and the skip is on disk when the delete returns.
     */
    @Test
    fun aRetryOnAPausedSendWaitsForResumeAndItsDeleteStartsNothingBesideIt() =
        withRaceServer { fixture ->
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the send to wait on its failed files") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            val operation = requireNotNull(fixture.operation)
            fixture.registry.update(operation.id) { it.copy(paused = true) }
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects.clear()
            fixture.server.onAttempt = { name -> if (name == "note-1.txt") held.await() }
            val first = requireNotNull(fixture.failedMessage(0))
            launch { fixture.controller.retryFailedSend(first) }
            settleSend()
            fixture.sender.resumeCollection(operation.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the send to be resumed") { fixture.operation?.paused == false }
            awaitUntil("the first file to be uploading again") { fixture.server.attempts.size == 4 }
            val uploading = fixture.controller.optimisticMessages.getValue(first.id)
            val delete = launch { fixture.controller.discardFailedSend(uploading) }
            awaitWithinTheMoment("the message to be withdrawn") { first.id !in fixture.controller.optimisticMessages }
            delete.join()
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val journaled = journal.read(fixture.account, fixture.group).single()
            assertEquals("the skip is on disk", CollectionChunkState.SKIPPED, journaled.chunks[0].state)
            settleSend()
            assertEquals("nothing starts beside the held upload", 4, fixture.server.attempts.size)
            held.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals("one upload at a time", 1, fixture.server.mostInFlight.get())
            assertEquals("the deleted file is never sent", 2, fixture.server.publishes.size)
        }

    /** The first Retry tap can arrive before the collection's short check for a lost connection completes. */
    @Test
    fun earlyRetryLeavesTheUploadToTheRunner() =
        withRaceServer { fixture ->
            val reject = CompletableDeferred<Unit>()
            fixture.server.rejects += "note-2.txt"
            fixture.server.onAttempt = { name -> if (name == "note-2.txt") reject.await() }
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the second upload") { fixture.server.attempts.size == 2 }
            reject.complete(Unit)
            awaitWithinTheMoment("early failure") { fixture.failedMessage(1) != null }
            val failed = requireNotNull(fixture.failedMessage(1))
            assertEquals(CollectionChunkState.UPLOADING, fixture.chunkState(1))
            fixture.server.rejects.clear()
            fixture.controller.retryFailedSend(failed)
            assertEquals(CollectionChunkState.PLANNED, fixture.chunkState(1))
            assertEquals(2, fixture.server.attempts.size)
            awaitUntil("the remaining messages to finish") { fixture.operation == null }
            assertEquals(listOf("note-1.txt", "note-2.txt", "note-3.txt"), fixture.server.uploads)
            assertEquals(1, fixture.server.mostInFlight.get())
        }

    /** A stale bubble tap cannot start an independent transfer once the person has cancelled the collection. */
    @Test
    fun cancellationOwnsTheFailedBubbleUntilTheRunnerSettles() =
        withRaceServer { fixture ->
            fixture.server.rejects += "note-2.txt"
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the summary") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val failed = requireNotNull(fixture.failedMessage(1))
            val id = requireNotNull(fixture.operation).id
            fixture.registry.update(id) { it.copy(cancelRequested = true) }
            fixture.server.rejects.clear()
            fixture.controller.retryFailedSend(failed)
            assertEquals(3, fixture.server.attempts.size)
        }

    /** Account switching ends the old session even when the failed messages stay in the same retained map. */
    @Test
    fun aSessionChangePausesTheSummaryWithoutWaitingForRetry() =
        withRaceServer { fixture ->
            fixture.server.rejects += "note-2.txt"
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the summary") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            settleSend()
            val failed = requireNotNull(fixture.failedMessage(1))
            fixture.state.switchMediaSessionForTest("other-account")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused without a tap") { fixture.operation?.paused == true }
            assertEquals(failed.id, fixture.failedMessage(1)?.id)
            assertEquals(3, fixture.server.attempts.size)
        }

    /** A retained message still owns its stored document even when the send has no successful file yet. */
    @Test
    fun resumeSendsAllFailedStoredDocumentsOnceAfterSwitchingBack() =
        withRaceServer { fixture ->
            val files =
                fixture.filesOnDisk(2).map { (uri, file) ->
                    uri to file.copy(nativeDraftAttachmentId = file.fileName).rememberingNativeDraftBody()
                }
            val server = fixture.server
            server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(files, caption = CAPTION)
            awaitUntil("both files failed") { fixture.operation?.failedChunks?.size == 2 }
            val state = fixture.state
            state.switchMediaSessionForTest("other-account")
            state.switchMediaSessionForTest(fixture.account)
            awaitUntil("the send paused") { fixture.operation?.paused == true }
            val paused = requireNotNull(fixture.operation)
            assertEquals(0, paused.published)
            assertTrue(paused.items.all { it.storedDraft != null })
            assertTrue(paused.chunks.any { it.clientToken != null })
            server.rejects -= "note-1.txt"
            val reopened = server.openController(state)
            try {
                reopened.retryMembers()
                val sender = ConversationMediaSender(state, reopened, state.appContext, fileBackedLimits = { null }) {}
                sender.resumeCollection(paused.id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("only the second document still failed") {
                    fixture.operation?.published == 1 && fixture.operation?.failedChunks?.size == 1
                }
                assertEquals(listOf("note-1.txt"), server.uploads)
                assertEquals(listOf<String?>(CAPTION), server.publishes)
                state.switchMediaSessionForTest("other-account")
                awaitUntil("the runner to pause before restart") { fixture.operation?.paused == true }
                awaitAttachmentCollectionJournal()
            } finally {
                reopened.onCleared()
            }
            resumeFromJournal(server, paused)
            assertEquals(listOf("note-1.txt", "note-2.txt"), server.uploads)
            assertEquals(listOf(CAPTION, null), server.publishes)
            assertEquals(1, server.mostInFlight.get())
        }

    /** Resume must not copy a rejected contact's generated name or phone number onto another document. */
    @Test
    fun resumedDocumentKeepsOnlyTheMentionWhenTheContactIsDiscarded() =
        withRaceServer { fixture ->
            val mention = "@npub1agent"
            val state = fixture.state
            val contact = File(state.appContext.cacheDir, "contact.vcf")
            contact.writeText("BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Ada Example\r\nTEL:+12025550123\r\nEND:VCARD\r\n")
            val card = PendingAttachment(contact.readBytes(), "text/vcard", contact.name)
            val server = fixture.server
            server.rejects += setOf("note-1.txt", contact.name)
            fixture.sendAddressedFiles(fixture.filesOnDisk(1) + (Uri.fromFile(contact) to card), mention)
            awaitUntil("both files failed") { fixture.operation?.failedChunks?.size == 2 }
            val failed = requireNotNull(fixture.operation)
            val token = requireNotNull(failed.chunks.last().clientToken)
            val retained = fixture.controller.retainedMediaUploads.get(collectionChunkKey(token))
            assertTrue(requireNotNull(retained?.caption).contains("Ada Example"))
            state.switchMediaSessionForTest("other-account")
            state.switchMediaSessionForTest(fixture.account)
            awaitUntil("paused after switching accounts") { fixture.operation?.paused == true }
            server.rejects -= "note-1.txt"
            val reopened = server.openController(state)
            try {
                reopened.retryMembers()
                val sender = ConversationMediaSender(state, reopened, state.appContext, fileBackedLimits = { null }) {}
                sender.resumeCollection(requireNotNull(fixture.operation).id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("only the vCard failed") {
                    fixture.operation?.published == 1 && fixture.operation?.failedChunks?.size == 1
                }
                reopened.discardFailedSend(requireNotNull(fixture.failedMessage(1)))
                awaitUntil("the collection to finish") { fixture.operation == null }
                assertEquals(listOf("note-1.txt"), server.uploads)
                assertEquals(listOf<String?>(mention), server.publishes)
            } finally {
                reopened.onCleared()
            }
        }

    /** Recreate the app and controller from disk without the failed upload or its in-memory caption. */
    private suspend fun TestScope.resumeFromJournal(
        server: RaceServer,
        operation: AttachmentCollectionOperation,
    ) {
        server.rejects.clear()
        val state = mediaSendReconciliationAppState()
        val controller = server.openController(state)
        try {
            controller.retryMembers()
            state.restoreCollectionOperations(operation.accountRef, operation.groupIdHex, readable = { true }) {
                CollectionTokenStatus.NOT_ACCEPTED
            }
            val restored = requireNotNull(state.attachmentCollections.operations.value[operation.id])
            assertEquals(CollectionChunkState.ACCEPTED, restored.chunks.first().state)
            assertEquals(listOf(true, false), restored.chunks.map { it.carriesCaption })
            val sender = ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { null }) {}
            sender.resumeCollection(operation.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the second document to publish after restart") { server.publishes.size == 2 }
        } finally {
            finishMediaFixture(controller, state)
        }
    }

    /** A tap while Resume owns reconciliation cannot invalidate its snapshot and strand the paused operation. */
    @Test
    fun retryDuringTheResumeClaimKeepsTheReconciliationSnapshot() =
        withRaceServer { fixture ->
            fixture.server.rejects += "note-2.txt"
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the summary") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val id = requireNotNull(fixture.operation).id
            val paused = requireNotNull(fixture.registry.update(id) { it.copy(paused = true) })
            assertTrue(claimCollectionResume(id))
            try {
                fixture.controller.retryFailedSend(requireNotNull(fixture.failedMessage(1)))
                assertEquals(paused, fixture.operation)
            } finally {
                releaseCollectionResume(id)
            }
            fixture.server.rejects.clear()
            fixture.sender.resumeCollection(id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the remaining upload") { fixture.operation == null }
            assertEquals(4, fixture.server.attempts.size)
        }

    private companion object {
        const val CAPTION = "Quarterly reports"
    }
}
