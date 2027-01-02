package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.CollectionSetAside
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.discardPausedCollection
import dev.ipf.whitenoise.android.ui.conversation.reconcilePausedPublications
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.profile.personTestGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Probes failures without giving the runner permission to send a withdrawn file again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionRecoveryRaceTest {
    /** A restored early photo with no local row still needs a native answer before Discard can release it. */
    @Test
    fun discardKeepsRestoredEarlyPhotoUntilNativeRejection() {
        val lookedUp = mutableListOf<String>()
        var unavailable = true
        val native =
            nativeBoundary { method, arguments ->
                check(method == "localSendStatus")
                lookedUp += arguments.last() as String
                if (unavailable) error("native token lookup unavailable")
                null
            }
        withRaceServer(native) { fixture ->
            val token = "early-photo-token"
            val (operation, photo) = fixture.earlyPhotoUpload(token)
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            assertTrue(journal.write(operation))
            fixture.state.restoreCollectionOperations(fixture.account, fixture.group, readable = { photo.isFile })
            val restored = requireNotNull(fixture.operation)
            assertTrue(restored.paused)
            assertTrue(restored.canDiscard)
            assertFalse(restored.chunks.single().admissionUnresolved)
            assertTrue(fixture.controller.optimisticMessages.isEmpty())
            fixture.state.clearToast()

            fixture.controller.cancelCollection(operation.id, discardPausedOnly = true)
            assertEquals(listOf(token, token), lookedUp)
            assertEquals(AppText.Resource(R.string.error_try_again), fixture.state.toast?.title)
            awaitAttachmentCollectionJournal()
            val cancelled = journal.read(fixture.account, fixture.group).single()
            assertTrue(cancelled.cancelRequested)
            assertTrue(cancelled.paused)
            assertFalse(requireNotNull(fixture.operation).canDiscard)
            assertEquals(operation.chunks.single(), cancelled.chunks.single())
            assertTrue(photo.isFile)

            unavailable = false
            fixture.sender.resumeCollection(operation.id)
            awaitUntil("confirmed cancellation releases the stored photo") { fixture.operation == null }
            awaitAttachmentCollectionJournal()
            assertEquals(listOf(token, token, token), lookedUp)
            assertFalse(photo.exists())
            assertTrue(journal.read(fixture.account, fixture.group).isEmpty())
            assertTrue(fixture.server.attempts.isEmpty())
            assertTrue(fixture.server.publishes.isEmpty())
        }
    }

    /** A definitive rejection lets Discard release a restored photo even though it has no optimistic row. */
    @Test
    fun discardReleasesRestoredEarlyPhotoAfterNativeRejection() {
        val lookedUp = mutableListOf<String>()
        val native =
            nativeBoundary { method, arguments ->
                check(method == "localSendStatus")
                lookedUp += arguments.last() as String
                null
            }
        withRaceServer(native) { fixture ->
            val token = "rejected-early-photo-token"
            val (operation, photo) = fixture.earlyPhotoUpload(token)
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            assertTrue(journal.write(operation))
            fixture.state.restoreCollectionOperations(fixture.account, fixture.group, readable = { photo.isFile }) {
                CollectionTokenStatus.UNRESOLVED
            }
            assertTrue(requireNotNull(fixture.operation).canDiscard)
            assertTrue(fixture.controller.optimisticMessages.isEmpty())
            fixture.state.clearToast()

            fixture.controller.cancelCollection(operation.id, discardPausedOnly = true)
            awaitUntil("confirmed discard releases the stored photo") { fixture.operation == null }
            awaitAttachmentCollectionJournal()
            assertEquals(listOf(token), lookedUp)
            assertFalse(photo.exists())
            assertTrue(journal.read(fixture.account, fixture.group).isEmpty())
            assertNull(fixture.state.toast)
            assertTrue(fixture.server.attempts.isEmpty())
            assertTrue(fixture.server.publishes.isEmpty())
        }
    }

    /** A pre-admission-flag journal still owns a failed send until MDK confirms what happened to its token. */
    @Test
    fun discardKeepsLegacyFailedPhotoUntilNativeRejection() {
        val lookedUp = mutableListOf<String>()
        var unavailable = true
        val native =
            nativeBoundary { method, arguments ->
                check(method == "localSendStatus")
                lookedUp += arguments.last() as String
                if (unavailable) error("native token lookup unavailable")
                null
            }
        withRaceServer(native) { fixture ->
            val token = "legacy-failed-photo-token"
            val (uploading, photo) = fixture.earlyPhotoUpload(token)
            val operation =
                uploading.withChunkState(
                    uploading.chunks.single().id,
                    CollectionChunkState.FAILED,
                    CollectionItemState.FAILED,
                    fixture.registry.now(),
                )
            val noBackupFiles = fixture.state.appContext.noBackupFilesDir
            val journal = AttachmentCollectionJournal(noBackupFiles)
            assertTrue(journal.write(operation))
            val record = File(noBackupFiles, "attachment_collections").walkTopDown().single { it.extension == "json" }
            val legacy = JSONObject(record.readText())
            legacy.getJSONArray("chunks").getJSONObject(0).remove("admissionUnresolved")
            record.writeText(legacy.toString())
            val savedOperation = journal.read(fixture.account, fixture.group).single()
            val savedChunk = savedOperation.chunks.single()
            assertFalse(savedChunk.admissionUnresolved)

            fixture.state.restoreCollectionOperations(fixture.account, fixture.group, readable = { photo.isFile })
            assertTrue(requireNotNull(fixture.operation).canDiscard)
            assertTrue(fixture.controller.optimisticMessages.isEmpty())
            fixture.state.clearToast()
            fixture.controller.cancelCollection(operation.id, discardPausedOnly = true)
            awaitAttachmentCollectionJournal()

            val cancelled = journal.read(fixture.account, fixture.group).singleOrNull()
            assertTrue("Discard must retain the original journal while MDK's answer is unknown", cancelled != null)
            val pending = requireNotNull(cancelled)
            assertTrue(pending.cancelRequested && pending.paused)
            assertFalse(requireNotNull(fixture.operation).canDiscard)
            assertEquals(CollectionChunkState.FAILED, pending.chunks.single().state)
            assertEquals(token, pending.chunks.single().clientToken)
            assertTrue(photo.isFile)
            assertEquals(AppText.Resource(R.string.error_try_again), fixture.state.toast?.title)
            assertEquals(listOf(token, token), lookedUp)

            unavailable = false
            fixture.sender.resumeCollection(operation.id)
            awaitUntil("confirmed rejection releases the legacy photo") { fixture.operation == null }
            awaitAttachmentCollectionJournal()
            assertEquals(listOf(token, token, token), lookedUp)
            assertFalse(photo.exists())
            assertTrue(journal.read(fixture.account, fixture.group).isEmpty())
            assertTrue(fixture.server.attempts.isEmpty())
            assertTrue(fixture.server.publishes.isEmpty())
        }
    }

    /** Resume reconciles the known acceptance and its draft even though another cancelled token is unknown. */
    @Test
    fun resumeCleansAcceptedDraftWhileOtherCancelledTokenStaysPaused() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val accepted = draftAttachment("accepted-original")
            val unknown = draftAttachment("unresolved-original")
            val engine = DraftUploadEngine(content("draft", accepted, unknown))
            val app = storedDraftAcceptanceAppState(engine)
            val group = personTestGroup("group", "Team", members = null).group
            val controller = ConversationController(app, initialGroup = group)
            val registry = app.attachmentCollections
            val journal = AttachmentCollectionJournal(app.appContext.noBackupFilesDir)
            val operation = cancelledDraftUpload(group.groupIdHex, registry.now(), listOf(accepted, unknown))
            try {
                assertTrue(journal.write(operation))
                app.restoreCollectionOperations("acct", group.groupIdHex, readable = { true }) {
                    CollectionTokenStatus.UNRESOLVED
                }
                assertTrue(controller.optimisticMessages.isEmpty())
                val sender = ConversationMediaSender(app, controller, app.appContext, fileBackedLimits = { null }) {}
                val lookedUp = mutableListOf<String>()
                sender.resumeCollection(operation.id) {
                    lookedUp += it
                    if (it == "token-0") CollectionTokenStatus.ACCEPTED else CollectionTokenStatus.UNRESOLVED
                }
                awaitUntil("known acceptance cleans only its draft file") {
                    val live = registry.operations.value[operation.id]
                    live
                        ?.items
                        ?.first()
                        ?.storedDraft
                        ?.consumed == true
                }
                awaitAttachmentCollectionJournal()
                val remaining = journal.read("acct", group.groupIdHex).single()
                assertEquals(listOf("token-0", "token-1"), lookedUp)
                assertTrue(remaining.cancelRequested)
                assertTrue(remaining.paused)
                assertEquals(CollectionChunkState.ACCEPTED, remaining.chunks.first().state)
                assertEquals(operation.chunks.last(), remaining.chunks.last())
                assertEquals(content("draft", unknown), engine.current)
                assertFalse("admit" in engine.calls)
                assertTrue(controller.optimisticMessages.isEmpty())
            } finally {
                finishMediaFixture(controller, app)
                Dispatchers.resetMain()
            }
        }

    /** A paused Discard commits each withdrawal even if the next native token cannot be resolved. */
    @Test
    fun partialDiscardSkipsConfirmedFileBeforeResume() =
        withRaceServer { fixture ->
            fixture.server.onPublish = { if (fixture.server.publishes.size > 1) error("admission response lost") }
            fixture.send(fixture.filesOnDisk(3))
            awaitUntil("two failed files") { fixture.operation?.failedChunks?.size == 2 }
            val withdrawn = requireNotNull(fixture.failedMessage(1))
            val unresolved = requireNotNull(fixture.failedMessage(2))
            fixture.state.switchMediaSessionForTest("other-account")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("collection paused") { fixture.operation?.paused == true }
            val operation = requireNotNull(fixture.operation)
            val controller = fixture.controller
            listOf(withdrawn, unresolved).forEach { controller.retainedMediaUploads.remove(it.id) }
            controller.discardPausedCollection(operation.id) { token ->
                if (token == withdrawn.record.messageIdHex) {
                    CollectionTokenStatus.NOT_ACCEPTED
                } else {
                    CollectionTokenStatus.UNRESOLVED
                }
            }
            assertTrue(withdrawn.id !in controller.optimisticMessages)
            assertTrue(unresolved.id in controller.optimisticMessages)
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            assertEquals(
                CollectionChunkState.SKIPPED,
                journal
                    .read(fixture.account, fixture.group)
                    .single()
                    .chunks[1]
                    .state,
            )

            val reopened = fixture.server.openController(fixture.state)
            try {
                reopened.retryMembers()
                fixture.server.onPublish = {}
                val state = fixture.state
                val sender = ConversationMediaSender(state, reopened, state.appContext, fileBackedLimits = { null }) {}
                sender.resumeCollection(operation.id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("remaining file sent") { fixture.operation == null }
                assertEquals(listOf("note-1.txt", "note-2.txt", "note-3.txt", "note-3.txt"), fixture.server.attempts)
            } finally {
                reopened.onCleared()
            }
        }

    /** Delete during a fresh Pending transfer cannot leave the rejected earlier token for Resume. */
    @Test
    fun deleteDuringPendingRetryKeepsFileOutOfJournal() {
        val native =
            nativeBoundary { method, _ ->
                check(method == "localSendStatus")
                null
            }
        withRaceServer(native) { fixture ->
            fixture.server.rejects += "note-2.txt"
            fixture.server.onPublish = {
                throw MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL)
            }
            fixture.send(fixture.filesOnDisk(2))
            awaitUntil("two failed files") { fixture.operation?.failedChunks?.size == 2 }
            val failed = requireNotNull(fixture.failedMessage(0))
            val retained = requireNotNull(fixture.controller.retainedMediaUploads.get(failed.id))
            assertNull(retained.uploadedReferences)
            assertTrue(requireNotNull(fixture.operation).chunks.first().admissionUnresolved)
            val held = CompletableDeferred<Unit>()
            fixture.server.onAttempt = { if (it == "note-1.txt") held.await() }
            try {
                fixture.controller.retryFailedSend(failed)
                awaitUntil("retry uploading") { fixture.server.attempts.size == 3 }
                val pending = fixture.controller.optimisticMessages.getValue(failed.id)
                assertEquals(MessageStatus.Pending, pending.status)
                assertFalse(requireNotNull(fixture.operation).chunks.first().admissionUnresolved)
                assertTrue(fixture.controller.cancelOptimisticSendResult(pending.record).isSuccess)
                val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
                assertEquals(
                    CollectionChunkState.SKIPPED,
                    journal
                        .read(fixture.account, fixture.group)
                        .single()
                        .chunks
                        .first()
                        .state,
                )
            } finally {
                held.complete(Unit)
            }
        }
    }

    /** A refused withdrawal after the native lookup keeps the failed row and its file available for retry. */
    @Test
    fun rejectedWithdrawalAfterLookupKeepsTheChunkRetryable() {
        var probed = false
        val native =
            nativeBoundary { method, _ ->
                check(method == "localSendStatus")
                probed = true
                null
            }
        withRaceServer(native) { fixture ->
            val held = pauseTwoFailedAdmissions(fixture)
            val failed = requireNotNull(fixture.failedMessage(0))
            val controller = fixture.controller
            val target = fixture.registry.discards.capture(fixture.account, fixture.group, failed.record.messageIdHex)
            assertTrue(held.chunks.first().admissionUnresolved)
            val refused =
                controller.cancelOptimisticSendResult(failed.record, capturedTarget = requireNotNull(target)) {
                    assertTrue(probed)
                    false
                }
            assertTrue(refused.isFailure)
            assertTrue(probed)
            assertEquals(held.chunks.first(), requireNotNull(fixture.operation).chunks.first())
            assertTrue(controller.optimisticMessages[failed.id] === failed)
            assertTrue(controller.cancelOptimisticSendResult(failed.record, capturedTarget = target).isSuccess)
            assertEquals(CollectionChunkState.SKIPPED, requireNotNull(fixture.operation).chunks.first().state)
            assertFalse(failed.id in controller.optimisticMessages)
        }
    }

    /** One retry step must retire a cancelled, rejected token before the main-thread loop can see it again. */
    @Test
    fun cancelledRetryAdvancesAfterNativeRejection() {
        val native =
            nativeBoundary { method, _ ->
                check(method == "localSendStatus")
                null
            }
        withRaceServer(native) { fixture ->
            val held = pauseTwoFailedAdmissions(fixture)
            val failed = requireNotNull(fixture.failedMessage(0))
            val now = fixture.registry.now()
            val session = fixture.state.mediaUploadSessionEpoch()
            val run = CollectionRun(held.id, fixture.account, fixture.group, session, caption = null)
            // Stop at the boundary between recording Cancel and removing its failed bubbles.
            val retry = fixture.registry.update(held.id) { it.withFailedRequeued(now).cancelUnaccepted(now) }
            val chunk = requireNotNull(retry?.nextChunk)
            assertTrue(chunk.admissionUnresolved)
            CollectionSetAside(fixture.state).retryQueued(run, chunk, failed, fixture.controller)
            val live = requireNotNull(fixture.operation)
            assertEquals(CollectionChunkState.CANCELLED, live.chunks.first().state)
            assertEquals(CollectionItemState.CANCELLED, live.items.first().state)
            assertEquals(live.chunks.last(), live.nextChunk)
            assertTrue(live.chunks.last().admissionUnresolved)
            assertEquals(2, fixture.server.attempts.size)
        }
    }

    /** A failed first lookup must not leave a later, accepted failed bubble outstanding until another Resume. */
    @Test
    fun resumeChecksLaterFailedRowsWhileTheFirstRemainsUnresolved() =
        withRaceServer { fixture ->
            val held = pauseTwoFailedAdmissions(fixture)
            val first = requireNotNull(fixture.failedMessage(0))
            val last = requireNotNull(fixture.failedMessage(1))
            val paused = requireNotNull(fixture.registry.update(held.id) { it.copy(cancelRequested = true) })
            val probes = mutableListOf<String>()
            val result =
                fixture.controller.reconcilePausedPublications(paused) { token ->
                    probes += token
                    if (token == first.record.messageIdHex) {
                        CollectionTokenStatus.UNRESOLVED
                    } else {
                        CollectionTokenStatus.ACCEPTED
                    }
                }
            assertNull(result)
            assertEquals(listOf(first.record.messageIdHex, last.record.messageIdHex), probes)
            val live = requireNotNull(fixture.operation)
            assertTrue(live.paused)
            assertTrue(live.chunks.first().admissionUnresolved)
            assertEquals(CollectionChunkState.ACCEPTED, live.chunks.last().state)
            assertTrue(first.id in fixture.controller.optimisticMessages)
            assertFalse(last.id in fixture.controller.optimisticMessages)
            assertEquals(2, fixture.server.attempts.size)
        }

    /** Pause the original runner with both publication requests dispatched and both replies lost. */
    private fun TestScope.pauseTwoFailedAdmissions(fixture: RaceFixture): AttachmentCollectionOperation {
        fixture.server.onPublish = { error("admission response lost") }
        fixture.send(fixture.filesOnDisk(2))
        awaitUntil("two failed files") { fixture.operation?.failedChunks?.size == 2 }
        fixture.state.switchMediaSessionForTest("other-account")
        fixture.state.switchMediaSessionForTest(fixture.account)
        awaitUntil("original runner paused") { fixture.operation?.paused == true }
        return requireNotNull(fixture.operation)
    }

    /** An unchanged Cancel snapshot with a failed native token cannot wake a blocked runner repeatedly. */
    @Test
    fun cancelWaitsForOutstandingNativeDecisionWhileCommitLockIsHeld() =
        withRaceServer { fixture ->
            fixture.server.rejects += "note-2.txt"
            fixture.server.onPublish = { error("admission response lost") }
            fixture.send(fixture.filesOnDisk(2))
            awaitUntil("two failed files") { fixture.operation?.failedChunks?.size == 2 }
            fixture.state.switchMediaSessionForTest("other-account")
            fixture.state.switchMediaSessionForTest(fixture.account)
            awaitUntil("original runner paused") { fixture.operation?.paused == true }
            val operation = requireNotNull(fixture.operation)
            fixture.registry.runners.withLock(operation.id) {
                fixture.registry.update(operation.id) { it.copy(paused = false) }
            }
            val session = fixture.state.mediaUploadSessionEpoch()
            val run = CollectionRun(operation.id, fixture.account, fixture.group, session, caption = null)
            val waiting =
                fixture.state.withGroupCommitLock(fixture.account, fixture.group) {
                    val cancellation = async { fixture.controller.cancelCollection(operation.id) }
                    awaitUntil("Cancel recorded") { fixture.operation?.cancelRequested == true }
                    val decision = async { CollectionSetAside(fixture.state).awaitDecision(run) }
                    runCurrent()
                    assertFalse(cancellation.isCompleted)
                    assertFalse(decision.isCompleted)
                    cancellation to decision
                }
            waiting.first.await()
            waiting.second.await()
            assertTrue(fixture.operation?.paused == true)
        }
}

/** Stages the operation-owned photo and records where the process stopped, during upload before admission. */
private fun RaceFixture.earlyPhotoUpload(token: String): Pair<AttachmentCollectionOperation, File> {
    val now = registry.now()
    val chunk = CollectionChunk("photo-chunk", 0, listOf("photo"), false, token, CollectionChunkState.UPLOADING)
    val operation =
        AttachmentCollectionOperation(
            id = "early-photo-discard",
            accountRef = account,
            groupIdHex = group,
            items = emptyList(),
            chunks = listOf(chunk),
            createdAtMs = now,
            updatedAtMs = now,
            sentEarly = true,
        )
    val context = state.appContext
    val photo = CollectionDraftSourceFiles(context.cacheDir).fileFor(context, operation, 0, ".jpg")
    photo.parentFile?.mkdirs()
    photo.writeBytes(byteArrayOf(1))
    val item =
        CollectionItem(
            "photo",
            Uri.fromFile(photo).toString(),
            CollectionItemKind.MEDIA,
            CollectionItemState.UPLOADING,
            heldMediaType = "image/jpeg",
        )
    return operation.copy(items = listOf(item)) to photo
}

/** A journaled cancellation of two independent native admissions backed by the same selected draft. */
private fun cancelledDraftUpload(
    groupIdHex: String,
    now: Long,
    files: List<SelectedMessageDraftAttachmentFfi>,
): AttachmentCollectionOperation {
    val items =
        files.map { file ->
            CollectionItem(
                file.id,
                "content://fixture/${file.id}",
                CollectionItemKind.DOCUMENT,
                CollectionItemState.UPLOADING,
                CollectionStoredDraft(file.id, 900L, file.mediaType),
            )
        }
    val chunks =
        items.mapIndexed { index, item ->
            CollectionChunk(
                id = "document-$index",
                index = index,
                itemIds = listOf(item.id),
                carriesCaption = false,
                clientToken = "token-$index",
                state = CollectionChunkState.UPLOADING,
                admissionUnresolved = true,
            )
        }
    val operation = AttachmentCollectionOperation("mixed-recovery", "acct", groupIdHex, items, chunks, now, now)
    return operation.cancelUnaccepted(now)
}
