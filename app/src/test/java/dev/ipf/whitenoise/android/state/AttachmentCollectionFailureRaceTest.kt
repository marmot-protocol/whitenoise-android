package dev.ipf.whitenoise.android.state

import android.net.Uri
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionSender
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.collectionChunkKey
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.retryCollectionChunk
import dev.ipf.whitenoise.android.ui.conversation.retryFailedCollectionChunks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a person does while the runner of a multi-file send is between two steps (#6519): a Retry while the caption
 * changes files or picks another file, a discard right after a failure or during a retry, a Resume beside a Retry
 * that is still uploading, and a file that fails before it is queued twice in a row. Each drives the shipping sender
 * and controller with a scripted server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionFailureRaceTest {
    /** A media server that rejects the files named in [rejects] and records what each call saw. */
    private class Server {
        val rejects: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        val attempts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val uploads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val publishes: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        val inFlight = AtomicInteger()
        val mostInFlight = AtomicInteger()

        /** Runs before an upload is answered, so a test can hold the upload open. */
        @Volatile
        var onAttempt: suspend (String) -> Unit = {}
    }

    /** Everything one test needs to drive and observe a send. */
    private class Fixture(
        val state: WhiteNoiseAppState,
        val controller: ConversationController,
        val sender: ConversationMediaSender,
        val server: Server,
    ) {
        val account: String = requireNotNull(controller.boundAccountRef)
        val group: String = controller.group.groupIdHex
        val registry: AttachmentCollectionRegistry
            get() = state.attachmentCollections
        val operation: AttachmentCollectionOperation?
            get() =
                registry.operations.value.values
                    .singleOrNull()

        /** Sends [documents] with [caption] through the composer's staged-send entry point. */
        fun send(
            documents: List<Pair<Uri, PendingAttachment>>,
            caption: String = "",
        ) {
            sender.sendStagedAttachments(
                imageSlots = emptyList(),
                documentUris = documents.map { it.first },
                caption = caption,
                preparedImageAttachments = emptyMap(),
                preparedDocumentAttachments = documents.toMap(),
            )
        }

        /** The failed message queued for the file at [index], if it has one. */
        fun failedMessage(index: Int): TimelineMessage? {
            val token = operation?.chunks?.getOrNull(index)?.clientToken
            val queued = token?.let { controller.optimisticMessages[collectionChunkKey(it)] }
            return queued?.takeIf { it.status == MessageStatus.Failed }
        }

        /** Where the file at [index] stands, or null once the send is over. */
        fun chunkState(index: Int): CollectionChunkState? = operation?.chunks?.getOrNull(index)?.state

        /** Which files carry the caption, in file order. */
        fun captionFlags(): List<Boolean> = operation?.chunks.orEmpty().map { it.carriesCaption }
    }

    /** Runs [block] with Main on the test scheduler, a scripted [Server], and the fixture cleaned up afterwards. */
    private fun withServer(block: suspend TestScope.(Fixture) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val server = Server()
            val controller =
                collectionLifecycleController(
                    state,
                    upload = { request ->
                        val name = request.attachments.single().fileName
                        server.attempts += name
                        server.mostInFlight.accumulateAndGet(server.inFlight.incrementAndGet(), ::maxOf)
                        try {
                            yield()
                            server.onAttempt(name)
                            if (name in server.rejects) error("the media server rejected $name")
                            server.uploads += name
                        } finally {
                            server.inFlight.decrementAndGet()
                        }
                    },
                    publish = { caption -> server.publishes += caption },
                )
            try {
                controller.retryMembers()
                val context = state.appContext
                val sender = ConversationMediaSender(state, controller, context, fileBackedLimits = { null }) {}
                block(Fixture(state, controller, sender, server))
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Lets queued work and the failure's settle time run, before a test asserts that nothing more happened. */
    private fun TestScope.settle() {
        repeat(SETTLE_ROUNDS) {
            Snapshot.sendApplyNotifications()
            testScheduler.advanceUntilIdle()
            Thread.sleep(1L)
        }
    }

    /** Runs what is due now until [condition] holds, without letting the test clock pass a failure's settle time. */
    private fun TestScope.awaitWithinTheMoment(
        description: String,
        condition: () -> Boolean,
    ) {
        repeat(MOMENT_ROUNDS) {
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            if (condition()) return
            Thread.sleep(1L)
        }
        fail("timed out waiting for $description")
    }

    /** Plain text files on disk, which a resumed send can read again from their URIs. */
    private fun Fixture.filesOnDisk(count: Int): List<Pair<Uri, PendingAttachment>> =
        List(count) { index ->
            val file = File(state.appContext.cacheDir, "note-${index + 1}.txt").apply { writeText("note $index") }
            Uri.fromFile(file) to PendingAttachment(file.readBytes(), "text/plain", file.name)
        }

    /**
     * The caption's file fails, and Retry failed is tapped while the caption is being moved to the next file. The
     * retried file keeps the caption, and the next file is not sent ahead of it from the plan read before the wait.
     */
    @Test
    fun aRetryDuringTheCaptionHandoverKeepsTheCaptionWithTheFirstFileSent() =
        withServer { fixture ->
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
            settle()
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
        withServer { fixture ->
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
            settle()
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            release.complete(Unit)
            awaitUntil("the other two files to be sent") { fixture.server.publishes.size == 2 }
            settle()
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
        withServer { fixture ->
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
            settle()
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
        withServer { fixture ->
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
        withServer { fixture ->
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
        withServer { fixture ->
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
     * On a paused send a Retry is deleted while it uploads, and the stopped upload ends before the delete gets the
     * commit lock, so the upload removes the message by itself. The delete still skips the file and returns once the
     * journal holds the skip, and Resume sends only the other failed file.
     */
    @Test
    fun aRetryOnAPausedSendDeletedAsItsUploadEndsIsLeftOutByResume() =
        withServer { fixture ->
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the send to wait on its failed files") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            val operation = requireNotNull(fixture.operation)
            fixture.registry.update(operation.id) { it.copy(paused = true) }
            fixture.server.onAttempt = { name -> if (name == "note-1.txt") held.await() }
            val first = requireNotNull(fixture.failedMessage(0))
            launch { fixture.controller.retryFailedSend(first) }
            awaitUntil("the first file to be uploading again") { fixture.server.attempts.size == 4 }
            val uploading = fixture.controller.optimisticMessages.getValue(first.id)
            launch { fixture.state.withGroupCommitLock(fixture.account, fixture.group) { release.await() } }
            val delete = launch { fixture.controller.discardFailedSend(uploading) }
            testScheduler.runCurrent()
            held.complete(Unit)
            awaitWithinTheMoment("the stopped upload to remove its message") {
                first.id !in fixture.controller.optimisticMessages
            }
            release.complete(Unit)
            delete.join()
            assertEquals("the deleted file is skipped", CollectionChunkState.SKIPPED, fixture.chunkState(0))
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val journaled = journal.read(fixture.account, fixture.group).single()
            assertEquals("a restart finds nothing to resume", CollectionChunkState.SKIPPED, journaled.chunks[0].state)
            fixture.server.rejects.clear()
            fixture.sender.resumeCollection(operation.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals("Resume leaves the file out", listOf("note-3.txt", "note-2.txt"), fixture.server.uploads)
        }

    /**
     * A Retry tapped on a failed message of a paused send is still uploading when Resume is tapped. The resumed
     * runner waits for that upload before it starts another, so the send keeps to one upload at a time.
     */
    @Test
    fun resumeWaitsForARetryThatIsStillUploading() =
        withServer { fixture ->
            fixture.server.rejects += setOf("note-1.txt", "note-3.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the send to wait on its failed files") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            val operation = requireNotNull(fixture.operation)
            fixture.registry.update(operation.id) { it.copy(paused = true) }
            val third = requireNotNull(fixture.failedMessage(2))
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects.clear()
            fixture.server.onAttempt = { name -> if (name == "note-3.txt") held.await() }
            launch { fixture.controller.retryFailedSend(third) }
            awaitUntil("the third file to be uploading") { fixture.server.attempts.size == 4 }
            fixture.sender.resumeCollection(operation.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the send to be resumed") { fixture.operation?.paused == false }
            settle()
            assertEquals("Resume starts no upload beside the retry", 4, fixture.server.attempts.size)
            held.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(1, fixture.server.mostInFlight.get())
            assertEquals(listOf("note-2.txt", "note-3.txt", "note-1.txt"), fixture.server.uploads)
            assertEquals(3, fixture.server.publishes.size)
        }

    /**
     * An account switch while a file is being prepared pauses the send with that file still marked as in preparation.
     * A Retry on an earlier failed message is uploading when Resume is tapped: the resumed runner waits for it before
     * it goes on with the interrupted file.
     */
    @Test
    fun resumeWaitsForARetryBeforeAnInterruptedPreparation() =
        withServer { fixture ->
            val second = CompletableDeferred<Unit>()
            fixture.server.rejects += "note-1.txt"
            fixture.server.onAttempt = { name -> if (name == "note-2.txt") second.await() }
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the second file to be uploading") { fixture.server.attempts.size == 2 }
            val operation = requireNotNull(fixture.operation)
            val preparing = CollectionChunkState.PREPARING to CollectionItemState.PREPARING
            val now = fixture.registry.now()
            // What the account switch leaves behind: the send paused, and the third file claimed for preparation.
            fixture.registry.update(operation.id) { live ->
                val third = live.chunks[2].id
                live.copy(paused = true).withChunkState(third, preparing.first, preparing.second, now)
            }
            second.complete(Unit)
            awaitUntil("the second file to be sent") { fixture.chunkState(1) == CollectionChunkState.ACCEPTED }
            val first = requireNotNull(fixture.failedMessage(0))
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects.clear()
            fixture.server.onAttempt = { name -> if (name == "note-1.txt") held.await() }
            launch { fixture.controller.retryFailedSend(first) }
            awaitUntil("the first file to be uploading again") { fixture.server.attempts.size == 3 }
            fixture.sender.resumeCollection(operation.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the send to be resumed") { fixture.operation?.paused == false }
            settle()
            assertEquals("Resume starts no upload beside the retry", 3, fixture.server.attempts.size)
            held.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(1, fixture.server.mostInFlight.get())
            assertEquals(listOf("note-2.txt", "note-1.txt", "note-3.txt"), fixture.server.uploads)
        }

    private companion object {
        const val CAPTION = "Quarterly reports"
        const val SETTLE_ROUNDS = 200
        const val MOMENT_ROUNDS = 5_000
    }
}
