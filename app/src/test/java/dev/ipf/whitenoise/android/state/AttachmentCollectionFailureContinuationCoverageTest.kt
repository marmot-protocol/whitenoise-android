package dev.ipf.whitenoise.android.state

import android.net.Uri
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.collectionChunkKey
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.retryCollectionChunk
import dev.ipf.whitenoise.android.ui.conversation.retryFailedCollectionChunks
import dev.ipf.whitenoise.android.ui.conversation.skipFailedCollectionChunks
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for #6519: one failed file never holds the files behind it. Drives the shipping composer sender and
 * conversation controller with a scripted media server, so a red result is a send that stopped at a failure, sent a
 * file or the caption twice, ran two uploads at once, or lost its failed files across a restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionFailureContinuationCoverageTest {
    /** A media server that rejects the files named in [rejects] and records what each call saw. */
    private class Server {
        val rejects: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        val rejectedPublishes: MutableSet<Int> = Collections.synchronizedSet(mutableSetOf())
        val attempts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val uploads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val publishes: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        val inFlight = AtomicInteger()
        val mostInFlight = AtomicInteger()
        val publishAttempts = AtomicInteger()

        /** Runs before an upload is answered, so a test can cut the connection or hold the upload open. */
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
        val operation: AttachmentCollectionOperation?
            get() =
                state.attachmentCollections.operations.value.values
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

        /** Whether the chat shows a failed message. */
        fun timelineHasFailure(): Boolean = controller.timeline.any { it.status == MessageStatus.Failed }

        /** The failed messages of the send, in the order of their files. */
        fun failedMessages(): List<TimelineMessage> =
            operation
                ?.failedChunks
                .orEmpty()
                .mapNotNull { it.clientToken }
                .mapNotNull { controller.optimisticMessages[collectionChunkKey(it)] }

        /** The names of the files whose failed messages wait in the chat. */
        fun failedFiles(): List<String> =
            operation
                ?.failedChunks
                .orEmpty()
                .mapNotNull { it.clientToken }
                .filter { controller.optimisticMessages[collectionChunkKey(it)]?.status == MessageStatus.Failed }
                .flatMap { token -> controller.pendingAttachmentsList(token).map { it.fileName } }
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
                    publish = { caption ->
                        if (server.publishAttempts.incrementAndGet() in server.rejectedPublishes) {
                            error("the relay rejected the message")
                        }
                        server.publishes += caption
                    },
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

    /** Twelve PDFs and one EPUB, the selection the issue was reported with. */
    private fun thirteenFiles(): List<Pair<Uri, PendingAttachment>> =
        List(12) { index ->
            val name = "report-%02d.pdf".format(index + 1)
            Uri.parse("content://collection.test/doc/$name") to
                PendingAttachment(ByteArray(64) { index.toByte() }, "application/pdf", name)
        } +
            (
                Uri.parse("content://collection.test/doc/book.epub") to
                    PendingAttachment(ByteArray(64) { 13 }, "application/epub+zip", "book.epub")
            )

    /** Plain text files on disk, which a resumed send can read again from their URIs. */
    private fun Fixture.filesOnDisk(count: Int): List<Pair<Uri, PendingAttachment>> =
        List(count) { index ->
            val file = File(state.appContext.cacheDir, "note-${index + 1}.txt").apply { writeText("note $index") }
            Uri.fromFile(file) to PendingAttachment(file.readBytes(), "text/plain", file.name)
        }

    /** Makes the device lose its network under the first upload of [name], which fails that upload. */
    private fun Fixture.dropConnectionUnder(name: String) {
        state.network.noteActiveNetworkSnapshot(isOnline = true)
        val dropped = AtomicBoolean()
        server.onAttempt = { attempt ->
            if (attempt == name && dropped.compareAndSet(false, true)) {
                state.network.noteActiveNetworkSnapshot(isOnline = false)
                error("the connection dropped")
            }
        }
    }

    /** Waits until the second file is back to waiting with the message it queued, and returns its chunk. */
    private fun TestScope.awaitSecondFileWaiting(fixture: Fixture): CollectionChunk {
        val second = { fixture.operation?.chunks?.get(1) }
        awaitUntil("the second file to wait with its message") {
            second()?.state == CollectionChunkState.PLANNED && second()?.clientToken != null
        }
        return requireNotNull(second())
    }

    /** Sends the thirteen files while the server rejects [rejected], and waits until nothing else can be sent. */
    private fun TestScope.sendThirteenRejecting(
        fixture: Fixture,
        rejected: Set<String>,
    ): AttachmentCollectionOperation {
        fixture.server.rejects += rejected
        fixture.send(thirteenFiles())
        awaitUntil("every other file to be sent without anyone acting") {
            fixture.server.publishes.size == 13 - rejected.size
        }
        awaitUntil("the send to wait on its failed files") {
            fixture.operation?.phase == CollectionOperationPhase.BLOCKED
        }
        return requireNotNull(fixture.operation)
    }

    /** Two files fail out of thirteen and the other eleven arrive with nobody touching the phone. */
    @Test
    fun failedFilesAreSetAsideAndEveryOtherFileIsSent() =
        withServer { fixture ->
            val rejected = setOf("report-02.pdf", "report-07.pdf")
            val operation = sendThirteenRejecting(fixture, rejected)
            val sent = thirteenFiles().map { it.second.fileName } - rejected
            assertEquals(sent, fixture.server.uploads)
            assertEquals(11, operation.published)
            assertEquals(2, operation.failed)
            assertEquals(13, operation.total)
            assertEquals(rejected.toList(), fixture.failedFiles())
            assertEquals("a failed file is tried once, not hammered", 13, fixture.server.attempts.size)
            awaitAttachmentCollectionJournal()
            val journaled =
                AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
                    .read(fixture.account, fixture.group)
                    .single()
            assertEquals(2, journaled.chunks.count { it.state == CollectionChunkState.FAILED })
            assertEquals(11, journaled.chunks.count { it.state == CollectionChunkState.ACCEPTED })
        }

    /** One action retries every failed file, and no file that was already sent goes out again. */
    @Test
    fun retryFailedSendsOnlyTheFailedFilesAndEachOnce() =
        withServer { fixture ->
            val rejected = setOf("report-02.pdf", "report-07.pdf")
            val operation = sendThirteenRejecting(fixture, rejected)
            fixture.server.rejects.clear()
            fixture.controller.retryFailedCollectionChunks(operation.id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(rejected.toList(), fixture.server.uploads.takeLast(2))
            assertEquals(thirteenFiles().map { it.second.fileName }.sorted(), fixture.server.uploads.sorted())
            assertEquals(13, fixture.server.publishes.size)
            assertEquals(1, fixture.server.mostInFlight.get())
            assertFalse(fixture.controller.timeline.any { it.status == MessageStatus.Failed })
        }

    /** Retry on one failed file sends that file and leaves the other failed file waiting. */
    @Test
    fun retryingOneFailedFileLeavesTheOtherWaiting() =
        withServer { fixture ->
            val operation = sendThirteenRejecting(fixture, setOf("report-02.pdf", "report-07.pdf"))
            fixture.server.rejects.clear()
            val seventh = operation.failedChunks.last()
            fixture.controller.retryCollectionChunk(operation.id, seventh.id)
            awaitUntil("the retried file to be sent") { fixture.server.publishes.size == 12 }
            awaitUntil("the send to wait again") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            assertEquals("report-07.pdf", fixture.server.uploads.last())
            assertEquals(listOf("report-02.pdf"), fixture.failedFiles())
            assertEquals(1, fixture.operation?.failed)
        }

    /** A Retry tapped on a failed message while another file uploads waits for that upload, then goes next. */
    @Test
    fun aRetryTappedMidSendNeverStartsASecondUpload() =
        withServer { fixture ->
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects += "report-02.pdf"
            fixture.server.onAttempt = { name -> if (name == "report-05.pdf") held.await() }
            fixture.send(thirteenFiles())
            awaitUntil("the fifth file to be uploading") { "report-05.pdf" in fixture.server.attempts }
            fixture.server.rejects.clear()
            val queued = fixture.controller.optimisticMessages.values
            val failed = queued.single { it.status == MessageStatus.Failed }
            fixture.controller.retryFailedSend(failed)
            fixture.controller.retryFailedSend(failed)
            settle()
            assertEquals("the retry waits for the upload in flight", 5, fixture.server.attempts.size)
            held.complete(Unit)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(1, fixture.server.mostInFlight.get())
            val aroundTheRetry = fixture.server.uploads.subList(3, 6)
            assertEquals(listOf("report-05.pdf", "report-02.pdf", "report-06.pdf"), aroundTheRetry)
            assertEquals(13, fixture.server.publishes.size)
        }

    /**
     * The caption's file fails: the caption goes with the next file instead, once, and the failed file is retried
     * without it. A restart, which no longer knows the caption, finds it already sent.
     */
    @Test
    fun aFailedCaptionFileHandsItsCaptionToTheNextFile() =
        withServer { fixture ->
            fixture.server.rejects += "note-1.txt"
            fixture.send(fixture.filesOnDisk(3), caption = "Quarterly reports")
            awaitUntil("the send to wait on the failed file") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            assertEquals(listOf("Quarterly reports", null), fixture.server.publishes)
            assertFalse("the failed file waits without a message", fixture.timelineHasFailure())
            awaitAttachmentCollectionJournal()
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val journaled = journal.read(fixture.account, fixture.group).single()
            assertEquals(CollectionChunkState.ACCEPTED, journaled.chunks.single { it.carriesCaption }.state)
            assertEquals(listOf(CollectionChunkState.FAILED), journaled.chunks.take(1).map { it.state })
            fixture.server.rejects.clear()
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf("Quarterly reports", null, null), fixture.server.publishes)
        }

    /** A message without the caption that was uploaded but not published reuses its upload when it is retried. */
    @Test
    fun aMessageThatFailedToPublishReusesItsUpload() =
        withServer { fixture ->
            fixture.server.rejectedPublishes += 2
            fixture.send(thirteenFiles().take(3), caption = "Quarterly reports")
            awaitUntil("the send to wait on the failed file") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf("Quarterly reports", null, null), fixture.server.publishes)
            assertEquals("no file is uploaded twice", 3, fixture.server.attempts.size)
        }

    /**
     * Every file fails, so the caption ends on the last one, the only one that keeps its failed message. Whichever
     * file is sent first afterwards takes the caption, here after the last one was discarded.
     */
    @Test
    fun whenEveryFileFailsTheCaptionGoesWithTheFirstFileSentAfterwards() =
        withServer { fixture ->
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt", "note-3.txt")
            fixture.send(fixture.filesOnDisk(3), caption = "Quarterly reports")
            awaitUntil("the send to wait on its failed files") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            val operation = requireNotNull(fixture.operation)
            assertEquals(listOf(false, false, true), operation.chunks.map { it.carriesCaption })
            assertEquals(listOf("note-3.txt"), fixture.failedFiles())
            fixture.controller.discardFailedSend(fixture.failedMessages().single())
            fixture.server.rejects.clear()
            fixture.controller.retryFailedCollectionChunks(operation.id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf("Quarterly reports", null), fixture.server.publishes)
            assertEquals(listOf("note-1.txt", "note-2.txt"), fixture.server.uploads)
        }

    /** The connection drops under the second file: it and the files behind it wait, then go when it is back. */
    @Test
    fun aLostConnectionHoldsTheRemainingFilesInsteadOfFailingThem() =
        withServer { fixture ->
            val files = thirteenFiles().take(5)
            fixture.dropConnectionUnder("report-02.pdf")
            fixture.send(files)
            awaitSecondFileWaiting(fixture)
            settle()
            val waiting = requireNotNull(fixture.operation)
            assertEquals("no later file is tried without a connection", 2, fixture.server.attempts.size)
            assertEquals(CollectionOperationPhase.RUNNING, waiting.phase)
            assertTrue("a lost connection fails no file", waiting.failedChunks.isEmpty())
            assertEquals(0, waiting.failed)
            fixture.state.network.noteActiveNetworkSnapshot(isOnline = true)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(files.map { it.second.fileName }, fixture.server.uploads)
            assertEquals(5, fixture.server.publishes.size)
        }

    /** A file discarded while it waits for the connection is skipped in the journal at once and is never sent. */
    @Test
    fun aFileDiscardedWhileItWaitsForTheConnectionIsNeverSent() =
        withServer { fixture ->
            fixture.dropConnectionUnder("report-02.pdf")
            fixture.send(thirteenFiles().take(3))
            val token = requireNotNull(awaitSecondFileWaiting(fixture).clientToken)
            val waiting = fixture.controller.optimisticMessages.getValue(collectionChunkKey(token))
            fixture.controller.discardFailedSend(waiting)
            // No wait for the journal here: the discard itself returns only once the skip is on disk.
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val journaled = journal.read(fixture.account, fixture.group).single()
            assertEquals("a restart finds nothing to resume", CollectionChunkState.SKIPPED, journaled.chunks[1].state)
            fixture.state.network.noteActiveNetworkSnapshot(isOnline = true)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(listOf("report-01.pdf", "report-03.pdf"), fixture.server.uploads)
        }

    /** Retry failed in an account session that has ended pauses the send for Resume and starts no upload. */
    @Test
    fun aRetryAfterTheSessionEndedPausesTheSend() =
        withServer { fixture ->
            val operation = sendThirteenRejecting(fixture, setOf("report-02.pdf", "report-07.pdf"))
            val lifetime = WhiteNoiseAppState::class.java.getDeclaredField("mediaUploadSessionLifetime")
            (lifetime.apply { isAccessible = true }.get(fixture.state) as StalenessGuard).advance()
            fixture.server.rejects.clear()
            fixture.controller.retryFailedCollectionChunks(operation.id)
            awaitUntil("the send to pause") { fixture.operation?.phase == CollectionOperationPhase.PAUSED }
            settle()
            assertEquals("a session that ended starts no upload", 13, fixture.server.attempts.size)
            assertEquals(2, fixture.controller.timeline.count { it.status == MessageStatus.Failed })
        }

    /** With the send paused, a Retry tapped while another of its failed messages is being sent starts no upload. */
    @Test
    fun retriesOnAPausedSendGoOneAtATime() =
        withServer { fixture ->
            val operation = sendThirteenRejecting(fixture, setOf("report-02.pdf", "report-07.pdf"))
            fixture.state.attachmentCollections.update(operation.id) { it.copy(paused = true) }
            val (second, seventh) = fixture.failedMessages()
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects.clear()
            fixture.server.onAttempt = { name -> if (name == "report-02.pdf") held.await() }
            val firstRetry = launch { fixture.controller.retryFailedSend(second) }
            awaitUntil("the second file to be uploading") { fixture.server.attempts.size == 14 }
            fixture.controller.retryFailedSend(seventh)
            settle()
            assertEquals("the other retry is declined meanwhile", 14, fixture.server.attempts.size)
            held.complete(Unit)
            awaitUntil("the second file to be sent") { fixture.server.publishes.size == 12 }
            // The count rises inside the publish, before the message settles, and a Retry in that gap is declined.
            firstRetry.join()
            fixture.controller.retryFailedSend(seventh)
            awaitUntil("the seventh file to be sent") { fixture.server.publishes.size == 13 }
            assertEquals(1, fixture.server.mostInFlight.get())
        }

    /** Skip failed ends the send with what was sent, and Cancel sending does the same. */
    @Test
    fun skippingOrCancellingTheFailedFilesKeepsWhatWasSent() {
        withServer { fixture ->
            val operation = sendThirteenRejecting(fixture, setOf("report-02.pdf", "report-07.pdf"))
            fixture.controller.skipFailedCollectionChunks(operation.id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(11, fixture.server.publishes.size)
            assertFalse(fixture.controller.timeline.any { it.status == MessageStatus.Failed })
        }
        withServer { fixture ->
            val operation = sendThirteenRejecting(fixture, setOf("report-02.pdf", "report-07.pdf"))
            fixture.controller.cancelCollection(operation.id)
            awaitUntil("the send to finish") { fixture.operation == null }
            assertEquals(11, fixture.server.publishes.size)
            assertEquals(13, fixture.server.attempts.size)
            assertFalse(fixture.controller.timeline.any { it.status == MessageStatus.Failed })
        }
    }

    /**
     * A record the previous release wrote while it was stuck on a failed file still loads: the sent file stays sent,
     * and Resume sends the failed file and the ones that were waiting behind it, each once.
     */
    @Test
    fun aRecordStuckOnAFailedFileLoadsAndResumesAfterAnUpgrade() =
        withServer { fixture ->
            val files = fixture.filesOnDisk(4)
            val record = stuckRecord(fixture.account, fixture.group, files.map { it.first.toString() })
            val stuck = decodeCollectionOperation(record.toByteArray())
            assertEquals(CollectionOperationPhase.PAUSED, stuck.phase)
            assertEquals(listOf("stuck:1"), stuck.failedChunks.map { it.id })
            assertTrue(AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir).write(stuck))
            fixture.state.restoreCollectionOperations(
                fixture.account,
                fixture.group,
                readable = { true },
                tokenStatus = { CollectionTokenStatus.NOT_ACCEPTED },
            )
            val restored = requireNotNull(fixture.operation)
            assertEquals(CollectionOperationPhase.PAUSED, restored.phase)
            assertEquals(1, restored.published)
            assertNull("a message MDK never took is sent afresh", restored.chunks[1].clientToken)
            fixture.sender.resumeCollection(restored.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("the resumed send to finish") { fixture.operation == null }
            assertEquals(files.drop(1).map { it.second.fileName }, fixture.server.uploads)
            assertEquals(3, fixture.server.publishes.size)
        }

    /** Resume queues a file that failed before it had a message, which no token probe can replan. */
    @Test
    fun resumeQueuesAFileThatFailedBeforeItWasQueued() {
        val stuck =
            decodeCollectionOperation(stuckRecord("account", "group", List(4) { "file:///note-$it" }).toByteArray())
                .let { it.copy(chunks = it.chunks.map { chunk -> chunk.copy(clientToken = null) }) }
        assertEquals(CollectionChunkState.FAILED, stuck.chunks[1].state)
        val resumed = stuck.resumedWithout(emptySet(), generation = 1, nowMs = 2L)
        assertTrue(resumed.failedChunks.isEmpty())
        assertEquals(List(3) { CollectionChunkState.PLANNED }, resumed.chunks.drop(1).map { it.state })
        assertEquals(CollectionChunkState.ACCEPTED, resumed.chunks.first().state)
    }

    /**
     * The journal text of a four-file send whose first file was sent and whose second failed with its message
     * queued, which held the last two. Written out by hand so that a change to how records are read shows up here.
     */
    private fun stuckRecord(
        account: String,
        group: String,
        uris: List<String>,
    ): String {
        val waiting = "QUEUED" to "PLANNED"
        val states = listOf("PUBLISHED" to "ACCEPTED", "FAILED" to "FAILED", waiting, waiting)
        val items =
            uris.indices.joinToString(",") { index ->
                """{"id":"d$index","uri":"${uris[index]}","kind":"DOCUMENT","state":"${states[index].first}"}"""
            }
        val chunks =
            uris.indices.joinToString(",") { index ->
                val token = if (index < 2) "\"${"%064x".format(index + 0xabc)}\"" else "null"
                """{"id":"stuck:$index","index":$index,"items":["d$index"],"caption":${index == 0},""" +
                    """"token":$token,"state":"${states[index].second}"}"""
            }
        val now = System.currentTimeMillis()
        return """{"v":1,"id":"stuck","account":"$account","group":"$group","created":$now,"updated":$now,""" +
            """"items":[$items],"cleanupOnly":false,"sentEarly":false,"chunks":[$chunks]}"""
    }

    private companion object {
        const val SETTLE_ROUNDS = 200
    }
}
