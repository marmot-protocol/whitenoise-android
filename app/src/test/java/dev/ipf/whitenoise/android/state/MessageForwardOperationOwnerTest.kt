package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Forward operation owner: live state, cancellation windows, automatic retry and slow-phase notices. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class MessageForwardOperationOwnerTest : MessageForwardingTestBase() {
    @Test
    fun operationOwnerPublishesLiveStateAndCancelsBeforeSending() =
        runTest {
            val uploadGate = CompletableDeferred<Unit>()
            val transport = RecordingForwardTransport(uploadGate = uploadGate)
            val owner = ForwardOperationOwner(scope = this, automaticRetryAttempts = 0)
            val session =
                ForwardSession(
                    scope = this,
                    messages = listOf(mediaPayload("media", "caption", "photo.jpg")),
                    targetGroupIds = listOf("target"),
                    transport = transport,
                )

            assertTrue(owner.start(session))
            runCurrent()
            assertEquals(
                ForwardTargetPhase.Uploading,
                owner.state.value
                    ?.targets
                    ?.single()
                    ?.phase,
            )
            assertTrue(owner.cancel())
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Cancelled, owner.state.value?.phase)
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
                ForwardOperationOwner(
                    scope = this,
                    automaticRetryAttempts = 0,
                    onTerminal = terminalSnapshots::add,
                )
            val session =
                ForwardSession(
                    scope = this,
                    messages = listOf(mediaPayload("media", null, "photo.jpg")),
                    targetGroupIds = listOf("target-a", "target-b"),
                    transport = transport,
                )

            assertTrue(owner.start(session))
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.PartialFailure, owner.state.value?.phase)
            assertTrue(owner.retry())
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Completed, owner.state.value?.phase)
            assertEquals(1, transport.uploadTargets.count { it == "target-a" })
            assertEquals(2, transport.uploadTargets.count { it == "target-b" })
            assertEquals(listOf("target-a" to 0, "target-b" to 0), transport.published)
            assertEquals(
                listOf(ForwardOperationPhase.PartialFailure, ForwardOperationPhase.Completed),
                terminalSnapshots.map(ForwardOperationSnapshot::phase),
            )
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
            val session =
                ForwardSession(
                    scope = this,
                    messages = listOf(mediaPayload("media", "caption", "photo.jpg")),
                    targetGroupIds = listOf("target"),
                    transport = transport,
                )

            assertTrue(owner.start(session))
            runCurrent()
            assertEquals(ForwardOperationPhase.Failed, owner.state.value?.phase)

            advanceTimeBy(999L)
            runCurrent()
            assertEquals(1, transport.uploadTargets.size)

            advanceTimeBy(1L)
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Completed, owner.state.value?.phase)
            assertEquals(2, transport.uploadTargets.size)
            assertEquals(listOf("target" to 0), transport.published)
            assertEquals(listOf(ForwardOperationPhase.Completed), terminalSnapshots.map { it.phase })
            owner.release()
        }

    /** Once a destination is sending, the forward can no longer be cancelled. */
    @Test
    fun operationCannotBeCancelledAfterPublishingBegins() =
        runTest {
            val snapshot =
                ForwardOperationSnapshot(
                    phase = ForwardOperationPhase.Running,
                    preparedAttachments = 0,
                    totalAttachments = 0,
                    targets =
                        listOf(
                            ForwardTargetProgress(
                                groupIdHex = "target",
                                phase = ForwardTargetPhase.Sending,
                                totalAttachments = 0,
                                totalMessages = 2,
                            ),
                        ),
                )

            assertFalse(snapshot.canCancel)
        }

    /** A publish held past the slow threshold shows the notice, stays uncancellable and still publishes only once. */
    @Test
    fun slowPublishShowsTheNoticeButStaysUncancellableAndPublishesOnce() =
        runTest {
            val publishGate = CompletableDeferred<Unit>()
            val transport = RecordingForwardTransport(publishGate = publishGate)
            val session = textSession(transport)

            session.start()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS - 1)
            runCurrent()
            assertFalse(
                session.state.value.targets
                    .single()
                    .slow,
            )
            advanceTimeBy(1)
            runCurrent()

            val slow = session.state.value
            assertEquals(ForwardTargetPhase.Sending, slow.targets.single().phase)
            assertTrue(slow.targets.single().slow)
            assertFalse(slow.canCancel)
            assertFalse(slow.canRetry)
            session.cancel()
            publishGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Completed, session.state.value.phase)
            assertFalse(
                session.state.value.targets
                    .single()
                    .slow,
            )
            assertEquals(listOf("target" to 0), transport.published)
        }

    /** A slow publish that ends at the deadline shows the notice first and is never sent a second time. */
    @Test
    fun slowPublishThatTimesOutIsNeverResent() =
        runTest {
            val transport =
                RecordingForwardTransport(
                    scriptedOutcomeOnce = mutableMapOf("target" to ScriptedAdmission.HoldQueued),
                    scriptedMessageIndex = 0,
                )
            val session =
                ForwardSession(
                    scope = this,
                    messages = listOf(textPayload("first", "first")),
                    targetGroupIds = listOf("target"),
                    transport = transport,
                )

            session.start()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS + 1)
            runCurrent()
            assertTrue(
                session.state.value.targets
                    .single()
                    .slow,
            )
            advanceUntilIdle()
            assertEquals(ForwardOperationPhase.Failed, session.state.value.phase)
            assertFalse(
                session.state.value.targets
                    .single()
                    .slow,
            )

            transport.releaseQueued()
            session.retryFailed()
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Completed, session.state.value.phase)
            assertEquals(listOf("target" to 0), transport.published)
            assertEquals(1, transport.admissionsOf("target", 0))
        }

    /** The upload notice belongs to the upload phase and clears as soon as the destination starts sending. */
    @Test
    fun slowUploadNoticeClearsWhenSendingStarts() =
        runTest {
            val uploadGate = CompletableDeferred<Unit>()
            val publishGate = CompletableDeferred<Unit>()
            val transport = RecordingForwardTransport(uploadGate = uploadGate, publishGate = publishGate)
            val session = mediaSession(transport)

            session.start()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS)
            runCurrent()
            assertEquals(
                ForwardTargetPhase.Uploading,
                session.state.value.targets
                    .single()
                    .phase,
            )
            assertTrue(
                session.state.value.targets
                    .single()
                    .slow,
            )

            uploadGate.complete(Unit)
            runCurrent()

            assertEquals(
                ForwardTargetPhase.Sending,
                session.state.value.targets
                    .single()
                    .phase,
            )
            assertFalse(
                session.state.value.targets
                    .single()
                    .slow,
            )
            publishGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(ForwardOperationPhase.Completed, session.state.value.phase)
        }

    /** A retry starts its own slow timer, so the failed attempt's earlier start can never mark it slow early. */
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
            assertEquals(ForwardOperationPhase.Failed, session.state.value.phase)

            session.retryFailed()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS - 1_000L)
            runCurrent()
            assertEquals(
                ForwardTargetPhase.Uploading,
                session.state.value.targets
                    .single()
                    .phase,
            )
            assertFalse(
                session.state.value.targets
                    .single()
                    .slow,
            )

            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(
                session.state.value.targets
                    .single()
                    .slow,
            )
            retryUpload.complete(Unit)
            advanceUntilIdle()
            assertEquals(ForwardOperationPhase.Completed, session.state.value.phase)
        }

    /** Slow preparation is announced well before the preparation deadline and cleared once that deadline fails it. */
    @Test
    fun slowPreparationIsAnnouncedBeforeThePreparationTimeout() =
        runTest {
            val transport = RecordingForwardTransport(materializeGates = ArrayDeque(listOf(CompletableDeferred())))
            val session = mediaSession(transport)

            session.start()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS)
            runCurrent()
            assertEquals(ForwardOperationPhase.Preparing, session.state.value.phase)
            assertTrue(session.state.value.preparationSlow)

            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Failed, session.state.value.phase)
            assertEquals(
                ForwardFailureStage.PreparationTimeout,
                session.state.value.targets
                    .single()
                    .failureStage,
            )
            assertFalse(session.state.value.preparationSlow)
        }

    /**
     * Once a destination has started publishing, Cancel stays off for the operation: a publish that timed out may
     * still land in MDK, so a failed destination with nothing counted as sent must not make Cancel available again
     * while another destination is still uploading.
     */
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
                ForwardSession(
                    scope = this,
                    messages = listOf(mediaPayload("media", null, "notes.txt")),
                    targetGroupIds = listOf("first", "second"),
                    transport = transport,
                )

            session.start()
            advanceTimeBy(FORWARD_PUBLISH_ADMISSION_MILLIS + 1)
            runCurrent()
            val snapshot = session.state.value
            val first = snapshot.targets.single { it.groupIdHex == "first" }
            val second = snapshot.targets.single { it.groupIdHex == "second" }
            assertEquals(ForwardOperationPhase.Running, snapshot.phase)
            assertEquals(ForwardFailureStage.PublishTimeout, first.failureStage)
            assertEquals(0, first.sentMessages)
            assertEquals(ForwardTargetPhase.Uploading, second.phase)
            assertFalse(snapshot.canCancel)

            session.cancel()
            secondUpload.complete(Unit)
            advanceUntilIdle()
            assertEquals(ForwardOperationPhase.PartialFailure, session.state.value.phase)
        }

    /** Cancelling while a slow upload is still running publishes nothing and leaves no slow notice behind. */
    @Test
    fun cancellingASlowUploadPublishesNothing() =
        runTest {
            val transport = RecordingForwardTransport(uploadGate = CompletableDeferred())
            val session = mediaSession(transport)

            session.start()
            advanceTimeBy(FORWARD_PHASE_SLOW_MILLIS)
            runCurrent()
            assertTrue(
                session.state.value.targets
                    .single()
                    .slow,
            )
            assertTrue(session.state.value.canCancel)

            session.cancel()
            advanceUntilIdle()

            assertEquals(ForwardOperationPhase.Cancelled, session.state.value.phase)
            assertFalse(
                session.state.value.targets
                    .single()
                    .slow,
            )
            assertEquals(emptyList<Pair<String, Int>>(), transport.published)
        }
}
