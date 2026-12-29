package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.withTokenStatuses
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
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
                val before = partlyAcceptedCollection(account, group, now)
                val journal = AttachmentCollectionJournal(state.appContext.noBackupFilesDir)
                val registry = state.attachmentCollections
                assertTrue(journal.write(before.cancelUnaccepted(now)))
                state.restoreCollectionOperations(account, group, readable = { true }) {
                    CollectionTokenStatus.UNRESOLVED
                }
                val restored = registry.operations.value.getValue(before.id)
                assertEquals(CollectionOperationPhase.PAUSED, restored.phase)
                assertEquals(IN_FLIGHT, restored.nextChunk?.clientToken)
                assertEquals(CollectionChunkState.ACCEPTED, restored.chunks[0].state)
                val sender =
                    ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { null }) {}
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
