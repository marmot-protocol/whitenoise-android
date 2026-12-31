package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionSender
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.retryFailedCollectionChunks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a multi-file send does while its journal cannot be written (#6519): a Cancel that lands while the runner takes
 * back a message whose token it could not record, and a delete whose skip the journal refuses. Each drives the
 * shipping sender and controller with a scripted server, and blocks the journal's own temporary path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionJournalFailureTest {
    /** Reopening a chat must not re-adopt a discarded document even if the provider still serves it. */
    @Test
    fun failedUnlinkKeepsLastDocumentOutOfRestoreUntilRetrySucceeds() = checkFailedUnlink(signOut = false)

    /** Retaining the account during sign-out must not make the stale provider file recoverable. */
    @Test
    fun failedUnlinkSurvivesSignOutAndReactivation() = checkFailedUnlink(signOut = true)

    /** Simulate a provider that still serves the original when metadata removal fails. */
    private fun checkFailedUnlink(signOut: Boolean) =
        withRaceServer { fixture ->
            val blocked = AtomicBoolean(true)
            val bulkAttempted = AtomicBoolean()
            val journal =
                AttachmentCollectionJournal(
                    fixture.state.appContext.noBackupFilesDir,
                    removeDirectory = {
                        bulkAttempted.set(true)
                        false
                    },
                    unlinkMetadata = { file ->
                        if (blocked.get()) throw IOException("unlink failed")
                        check(file.delete())
                    },
                )
            val registry = AttachmentCollectionRegistry(journal)
            val uri = Uri.parse("content://provider/document/1")
            val resolver = fixture.state.appContext.contentResolver
            shadowOf(resolver).registerInputStreamSupplier(uri) { "document".byteInputStream() }
            val item = CollectionItem("file", uri.toString(), CollectionItemKind.DOCUMENT)
            val plan = listOf(PlannedCollectionItem(item.id, item.kind, 8L))
            val chunks = planAttachmentChunks("send", plan)
            val now = registry.now()
            val op =
                AttachmentCollectionOperation("send", fixture.account, fixture.group, listOf(item), chunks, now, now)
            assertTrue(registry.start(op))
            try {
                registry.update(op.id) { it.skipItems(setOf(item.id), registry.now()) }
                awaitAttachmentCollectionJournal()
                assertTrue(registry.operations.value.isEmpty())
                if (signOut) {
                    registry.forgetAccount(fixture.account)
                    awaitAttachmentCollectionJournal()
                    assertTrue(bulkAttempted.get())
                }
                val stale = journal.read(fixture.account, fixture.group).single()
                val storedUri = Uri.parse(stale.items.single().uri)
                assertEquals("document", resolver.openInputStream(storedUri)?.bufferedReader()?.use { it.readText() })
                assertTrue(registry.journaledFor(fixture.account, fixture.group).isEmpty())
                val admission = registry.admissions.begin(fixture.account, fixture.group)
                assertFalse(registry.adopt(stale, admission))
            } finally {
                blocked.set(false)
                registry.journaledFor(fixture.account, fixture.group)
            }
            assertTrue(journal.read(fixture.account, fixture.group).isEmpty())
            assertFalse(registry.draftReleaseJournal.holds(op.id))
        }

    /** Makes every write of the one journal record fail until the returned directory is deleted. */
    private fun RaceFixture.blockJournal(): File {
        awaitAttachmentCollectionJournal()
        val records = File(state.appContext.noBackupFilesDir, "attachment_collections")
        val journal = records.walkTopDown().single { it.isFile }
        // Atomic writes use this temporary path. A directory there refuses writes regardless of Unix uid.
        val blockedWrite = File(journal.parentFile, "${journal.name}.tmp")
        assertTrue(blockedWrite.mkdir())
        return blockedWrite
    }

    /** Registers a two-file send built by hand and returns the run that drives it. */
    private fun RaceFixture.startTwoFiles(id: String): CollectionRun {
        val files = filesOnDisk(2)
        val planned = files.indices.map { PlannedCollectionItem("d$it", CollectionItemKind.DOCUMENT, 64L) }
        val items = planned.zip(files) { item, file -> CollectionItem(item.id, file.first.toString(), item.kind) }
        val now = registry.now()
        val chunks = planAttachmentChunks(id, planned)
        assertTrue(registry.start(AttachmentCollectionOperation(id, account, group, items, chunks, now, now)))
        val epoch = state.mediaUploadSessionEpoch()
        return CollectionRun(id, account, group, epoch, null, preparedDocuments = files.toMap())
    }

    /**
     * The journal cannot record the first file's token, and the runner waits for the commit lock to take the queued
     * message back. The temporary write failure clears before Cancel lands in that wait. The durable Cancel ends
     * the send without uploading either file, and the runner stops.
     */
    @Test
    fun aCancelDuringAFailedTokenWriteEndsTheSend() =
        withRaceServer { fixture ->
            val release = CompletableDeferred<Unit>()
            val run = fixture.startTwoFiles("cancelled")
            val blockedWrite = fixture.blockJournal()
            launch { fixture.state.withGroupCommitLock(fixture.account, fixture.group) { release.await() } }
            testScheduler.runCurrent()
            val runner = launch { AttachmentCollectionSender { fixture.sender }.drive(run, null) }
            try {
                awaitUntil("the first file's message to be queued") {
                    fixture.chunkState(0) == CollectionChunkState.UPLOADING
                }
                awaitAttachmentCollectionJournal()
                val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
                assertNull(
                    journal
                        .read(fixture.account, fixture.group)
                        .single()
                        .chunks
                        .first()
                        .clientToken,
                )
                assertEquals("nothing uploads before its token is recorded", 0, fixture.server.attempts.size)
                assertTrue(blockedWrite.delete())
                val cancel = launch { fixture.controller.cancelCollection(run.operationId) }
                awaitUntil("Cancel is recorded before the withdrawal can finish") {
                    fixture.operation?.cancelRequested == true
                }
                assertTrue(journal.read(fixture.account, fixture.group).single().cancelRequested)
                release.complete(Unit)
                val turning = stopIfStillTurning(runner)
                awaitUntil("the runner to stop") { !runner.isActive }
                cancel.join()
                assertFalse("the runner stops once the cancelled send is settled", turning())
                assertNull("the cancelled send is over", fixture.operation)
                assertEquals(0, fixture.server.attempts.size)
            } finally {
                release.complete(Unit)
                blockedWrite.delete()
                runner.cancel()
            }
        }

    /**
     * The journal refuses the skip of a deleted file. The delete still returns, the file stays out of this run, and
     * the send's next change writes the skip. Until then the record on disk is the older one, which is the limit the
     * discard's contract names.
     */
    @Test
    fun aDeleteTheJournalRefusesKeepsTheFileOutAndIsRecordedWithTheNextChange() =
        withRaceServer { fixture ->
            val held = CompletableDeferred<Unit>()
            fixture.server.rejects += setOf("note-1.txt", "note-2.txt")
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("the send to wait on its failed files") {
                fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            val operation = requireNotNull(fixture.operation)
            val blockedWrite = fixture.blockJournal()
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            val onDisk = {
                val record = journal.read(fixture.account, fixture.group).single()
                record.chunks[0].state
            }
            try {
                fixture.controller.discardFailedSend(requireNotNull(fixture.failedMessage(0)))
                assertEquals("the file is skipped for this run", CollectionChunkState.SKIPPED, fixture.chunkState(0))
                assertEquals("the refused write leaves the older record", CollectionChunkState.FAILED, onDisk())
                assertTrue(blockedWrite.delete())
                fixture.server.rejects.clear()
                fixture.server.onAttempt = { name -> if (name == "note-2.txt") held.await() }
                fixture.controller.retryFailedCollectionChunks(operation.id)
                awaitUntil("the second file to be uploading again") { fixture.server.attempts.size == 4 }
                awaitAttachmentCollectionJournal()
                assertEquals("the next change records the skip", CollectionChunkState.SKIPPED, onDisk())
                held.complete(Unit)
                awaitUntil("the send to finish") { fixture.operation == null }
                assertEquals(listOf("note-3.txt", "note-2.txt"), fixture.server.uploads)
            } finally {
                blockedWrite.delete()
            }
        }

    /**
     * Watches [runner] for two seconds of real time while the test scheduler runs, and cancels it if it is still
     * active then, so a runner that turns without end fails the test instead of hanging it. Returns whether it had to.
     */
    private fun CoroutineScope.stopIfStillTurning(runner: Job): () -> Boolean {
        var turning = false
        launch {
            repeat(WATCH_ROUNDS) {
                if (!runner.isActive) return@launch
                yield()
                Thread.sleep(WATCH_STEP_MS)
            }
            turning = runner.isActive
            runner.cancel()
        }
        return { turning }
    }

    private companion object {
        const val WATCH_ROUNDS = 400
        const val WATCH_STEP_MS = 5L
    }
}
