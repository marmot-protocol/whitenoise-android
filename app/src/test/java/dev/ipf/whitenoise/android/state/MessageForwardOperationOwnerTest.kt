package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.ForwardOperationPhase.Cancelled
import dev.ipf.whitenoise.android.state.ForwardOperationPhase.Completed
import dev.ipf.whitenoise.android.state.ForwardOperationPhase.Failed
import dev.ipf.whitenoise.android.state.ForwardOperationPhase.PartialFailure
import dev.ipf.whitenoise.android.state.ForwardOperationPhase.Preparing
import dev.ipf.whitenoise.android.state.ForwardOperationPhase.Running
import dev.ipf.whitenoise.android.state.ForwardTargetPhase.Sending
import dev.ipf.whitenoise.android.state.ForwardTargetPhase.Uploading
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class MessageForwardOperationOwnerTest : MessageForwardingTestBase() {
    @Test
    fun operationOwnerPublishesLiveStateAndCancelsBeforeSending() =
        runTest {
            val transport = RecordingForwardTransport(uploadGate = CompletableDeferred())
            val owner = ForwardOperationOwner(scope = this, automaticRetryAttempts = 0)
            assertTrue(owner.start(forwardSession(transport, mediaPayload("media", "caption", "photo.jpg"))))
            runCurrent()
            assertEquals(
                Uploading,
                owner.state.value
                    ?.targets
                    ?.single()
                    ?.phase,
            )
            assertTrue(owner.cancel())
            advanceUntilIdle()
            assertEquals(Cancelled, owner.state.value?.phase)
            assertTrue(transport.published.isEmpty())
            assertTrue(owner.dismiss())
            assertEquals(null, owner.state.value)
        }

    @Test
    fun operationOwnerRetriesOnlyFailedTargetsAndRetainsTerminalState() =
        runTest {
            val terminalSnapshots = mutableListOf<ForwardOperationSnapshot>()
            val transport = RecordingForwardTransport(failUploadOnceFor = mutableSetOf("target-b"))
            val owner =
                ForwardOperationOwner(scope = this, automaticRetryAttempts = 0, onTerminal = terminalSnapshots::add)
            val session =
                forwardSession(
                    transport,
                    mediaPayload("media", null, "photo.jpg"),
                    targets = listOf("target-a", "target-b"),
                )
            assertTrue(owner.start(session))
            advanceUntilIdle()
            assertEquals(PartialFailure, owner.state.value?.phase)
            assertTrue(owner.retry())
            advanceUntilIdle()
            assertEquals(Completed, owner.state.value?.phase)
            assertEquals(1, transport.uploadTargets.count { it == "target-a" })
            assertEquals(2, transport.uploadTargets.count { it == "target-b" })
            assertEquals(listOf("target-a" to 0, "target-b" to 0), transport.published)
            assertEquals(listOf(PartialFailure, Completed), terminalSnapshots.map(ForwardOperationSnapshot::phase))
            owner.release()
        }

    @Test
    fun operationOwnerAutomaticallyRetriesOnceWithoutDuplicatePublish() =
        runTest {
            val terminalSnapshots = mutableListOf<ForwardOperationSnapshot>()
            val transport = RecordingForwardTransport(failUploadOnceFor = mutableSetOf("target"))
            val owner =
                ForwardOperationOwner(
                    scope = this,
                    automaticRetryAttempts = 1,
                    retryDelayMillis = { 1_000L },
                    onTerminal = terminalSnapshots::add,
                )
            assertTrue(owner.start(forwardSession(transport, mediaPayload("media", "caption", "photo.jpg"))))
            runCurrent()
            assertEquals(Failed, owner.state.value?.phase)
            advanceAndRun(999L)
            assertEquals(1, transport.uploadTargets.size)
            advanceTimeBy(1L)
            advanceUntilIdle()
            assertEquals(Completed, owner.state.value?.phase)
            assertEquals(2, transport.uploadTargets.size)
            assertEquals(listOf("target" to 0), transport.published)
            assertEquals(listOf(Completed), terminalSnapshots.map { it.phase })
            owner.release()
        }

    @Test
    fun operationCannotBeCancelledAfterPublishingBegins() =
        runTest {
            val snapshot =
                ForwardOperationSnapshot(
                    phase = Running,
                    preparedAttachments = 0,
                    totalAttachments = 0,
                    targets = listOf(ForwardTargetProgress("target", Sending, totalAttachments = 0, totalMessages = 2)),
                )
            assertFalse(snapshot.canCancel)
        }

    @Test
    fun slowPublishShowsTheNoticeButStaysUncancellableAndPublishesOnce() =
        runTest {
            val publishGate = CompletableDeferred<Unit>()
            val transport = RecordingForwardTransport(publishGate = publishGate)
            val session = textSession(transport)
            session.start()
            advanceAndRun(FORWARD_PHASE_SLOW_MILLIS - 1)
            assertFalse(session.onlyTarget().slow)
            advanceAndRun(1)
            val slow = session.state.value
            assertEquals(Sending, slow.targets.single().phase)
            assertTrue(slow.targets.single().slow)
            assertFalse(slow.canCancel)
            assertFalse(slow.canRetry)
            session.cancel()
            publishGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(Completed, session.state.value.phase)
            assertFalse(session.onlyTarget().slow)
            assertEquals(listOf("target" to 0), transport.published)
        }

    @Test
    fun slowPublishThatTimesOutIsNeverResent() =
        runTest {
            val transport =
                RecordingForwardTransport(
                    scriptedOutcomeOnce = mutableMapOf("target" to ScriptedAdmission.HoldQueued),
                    scriptedMessageIndex = 0,
                )
            val session = forwardSession(transport, textPayload("first", "first"))
            session.start()
            advanceAndRun(FORWARD_PHASE_SLOW_MILLIS + 1)
            assertTrue(session.onlyTarget().slow)
            advanceUntilIdle()
            assertEquals(Failed, session.state.value.phase)
            assertFalse(session.onlyTarget().slow)
            transport.releaseQueued()
            session.retryFailed()
            advanceUntilIdle()
            assertEquals(Completed, session.state.value.phase)
            assertEquals(listOf("target" to 0), transport.published)
            assertEquals(1, transport.admissionsOf("target", 0))
        }

    @Test
    fun slowUploadNoticeClearsWhenSendingStarts() =
        runTest {
            val uploadGate = CompletableDeferred<Unit>()
            val publishGate = CompletableDeferred<Unit>()
            val session = mediaSession(RecordingForwardTransport(uploadGate = uploadGate, publishGate = publishGate))
            session.start()
            advanceAndRun(FORWARD_PHASE_SLOW_MILLIS)
            assertEquals(Uploading, session.onlyTarget().phase)
            assertTrue(session.onlyTarget().slow)
            uploadGate.complete(Unit)
            runCurrent()
            assertEquals(Sending, session.onlyTarget().phase)
            assertFalse(session.onlyTarget().slow)
            publishGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(Completed, session.state.value.phase)
        }

    @Test
    fun retryIsNotMarkedSlowByAnEarlierAttemptsTimer() =
        runTest {
            val firstUpload = CompletableDeferred<Unit>()
            val retryUpload = CompletableDeferred<Unit>()
            val transport =
                RecordingForwardTransport(
                    failUploadOnceFor = mutableSetOf("target"),
                    uploadGates = ArrayDeque(listOf(firstUpload, retryUpload)),
                )
            val session = mediaSession(transport)
            session.start()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS - 5_000L)
            firstUpload.complete(Unit)
            runCurrent()
            assertEquals(Failed, session.state.value.phase)
            session.retryFailed()
            advanceAndRun(FORWARD_PHASE_SLOW_MILLIS - 1_000L)
            assertEquals(Uploading, session.onlyTarget().phase)
            assertFalse(session.onlyTarget().slow)
            advanceAndRun(1_000L)
            assertTrue(session.onlyTarget().slow)
            retryUpload.complete(Unit)
            advanceUntilIdle()
            assertEquals(Completed, session.state.value.phase)
        }

    @Test
    fun slowPreparationIsAnnouncedBeforeThePreparationTimeout() =
        runTest {
            val transport = RecordingForwardTransport(materializeGates = ArrayDeque(listOf(CompletableDeferred())))
            val session = mediaSession(transport)
            session.start()
            advanceAndRun(FORWARD_PHASE_SLOW_MILLIS)
            assertEquals(Preparing, session.state.value.phase)
            assertTrue(session.state.value.preparationSlow)
            advanceUntilIdle()
            assertEquals(Failed, session.state.value.phase)
            assertEquals(ForwardFailureStage.PreparationTimeout, session.onlyTarget().failureStage)
            assertFalse(session.state.value.preparationSlow)
        }

    @Test
    fun aPublishTimeoutKeepsCancelOffWhileAnotherDestinationIsStillUploading() =
        runTest {
            val secondUpload = CompletableDeferred<Unit>()
            val transport =
                RecordingForwardTransport(
                    scriptedOutcomeOnce = mutableMapOf("first" to ScriptedAdmission.StallAdmission),
                    scriptedMessageIndex = 0,
                    uploadGateFor = mapOf("second" to secondUpload),
                )
            val session =
                forwardSession(transport, mediaPayload("media", null, "notes.txt"), targets = listOf("first", "second"))
            session.start()
            advanceAndRun(FORWARD_PUBLISH_ADMISSION_MILLIS + 1)
            val snapshot = session.state.value
            val first = snapshot.targets.single { it.groupIdHex == "first" }
            val second = snapshot.targets.single { it.groupIdHex == "second" }
            assertEquals(Running, snapshot.phase)
            assertEquals(ForwardFailureStage.PublishTimeout, first.failureStage)
            assertEquals(0, first.sentMessages)
            assertEquals(Uploading, second.phase)
            assertFalse(snapshot.canCancel)
            session.cancel()
            secondUpload.complete(Unit)
            advanceUntilIdle()
            assertEquals(PartialFailure, session.state.value.phase)
        }

    @Test
    fun cancellingASlowUploadPublishesNothing() =
        runTest {
            val transport = RecordingForwardTransport(uploadGate = CompletableDeferred())
            val session = mediaSession(transport)
            session.start()
            advanceAndRun(FORWARD_PHASE_SLOW_MILLIS)
            assertTrue(session.onlyTarget().slow)
            assertTrue(session.state.value.canCancel)
            session.cancel()
            advanceUntilIdle()
            assertEquals(Cancelled, session.state.value.phase)
            assertFalse(session.onlyTarget().slow)
            assertEquals(emptyList<Pair<String, Int>>(), transport.published)
        }

    private fun TestScope.advanceAndRun(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }
}
