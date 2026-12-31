package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.ui.conversation.CollectionRun
import dev.ipf.whitenoise.android.ui.conversation.CollectionSetAside
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.cancelCollection
import dev.ipf.whitenoise.android.ui.conversation.discardPausedCollection
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Probes failures without giving the runner permission to send a withdrawn file again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionRecoveryRaceTest {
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
