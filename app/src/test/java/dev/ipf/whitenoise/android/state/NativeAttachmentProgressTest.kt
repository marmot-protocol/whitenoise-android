package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.ui.conversation.media.canRequestAttachmentOpen
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartAttachmentDownload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeAttachmentProgressTest {
    @Test
    fun bodyProgressResetsOnlyAcrossBodyIdentity() {
        val reducer = NativeAttachmentProgressReducer()
        assertEquals(80uL, reducer.update(mediaSendTransferStatus(received = 80u)).received)
        assertEquals(80uL, reducer.update(mediaSendTransferStatus(received = 20u)).received)
        assertEquals(5uL, reducer.update(mediaSendTransferStatus(attempt = 2u, received = 5u)).received)
        assertEquals(0uL, reducer.update(mediaSendTransferStatus(attempt = 2u, reference = "replacement")).received)
    }

    /** A policy hold stops progress until MDK reports an ordinary resumable pause. */
    @Test
    fun policyHoldSurvivesTheProgressProjectionAndClearsOnReplacement() {
        val reducer = NativeAttachmentProgressReducer()
        val paused = mediaSendTransferStatus(phase = AttachmentTransferStateFfi.PAUSED)
        val held = reducer.update(paused.copy(policyBlockReason = PolicyBlockReasonFfi.DISABLED))
        assertEquals(PolicyBlockReasonFfi.DISABLED, held.policyBlockReason)
        assertEquals(
            AttachmentTransferState.Remote,
            attachmentFilePresentationState(AttachmentTransferState.Remote, held, AttachmentCancellationState.None),
        )
        val resumed = reducer.update(paused)
        assertNull(resumed.policyBlockReason)
        assertEquals(
            AttachmentTransferState.Downloading,
            attachmentFilePresentationState(AttachmentTransferState.Remote, resumed, AttachmentCancellationState.None),
        )
    }

    /** Unknown, zero or inconsistent lengths never fabricate a percentage. */
    @Test
    fun invalidOrUnknownTotalRemainsIndeterminate() {
        val reducer = NativeAttachmentProgressReducer()
        assertNull(reducer.update(mediaSendTransferStatus(total = null, received = 80u)).fraction)
        assertNull(reducer.update(mediaSendTransferStatus(total = 0u)).fraction)
        assertNull(reducer.update(mediaSendTransferStatus(total = 10u, received = 80u)).fraction)
        assertEquals(0.8f, reducer.update(mediaSendTransferStatus(received = 80u)).fraction!!, 0.001f)
        assertNull(reducer.update(mediaSendTransferStatus(phase = AttachmentTransferStateFfi.DECRYPTING)).fraction)
    }

    @Test
    fun flowClearsInitialAndCompletedObservation() =
        runTest {
            val feed = queuedStatusTransferFeed(listOf(mediaSendTransferStatus(received = 50u)))
            val updates = nativeAttachmentProgressFlow { feed }.toList()
            assertEquals(listOf(null, AttachmentTransferStateFfi.DOWNLOADING, null), updates.map { it?.phase })
            assertEquals(1, feed.closes)
            assertEquals(listOf(null), nativeAttachmentProgressFlow { null }.toList())
        }

    @Test
    fun failedObservationClearsProgressAndClosesHandle() =
        runTest {
            var reads = 0
            var closed = 0
            val feed =
                object : NativeTransferFeed {
                    override suspend fun next(): AttachmentTransferSnapshotFfi {
                        if (reads++ > 0) throw java.io.IOException("observer failed")
                        return AttachmentTransferSnapshotFfi(listOf(mediaSendTransferStatus(received = 50u)))
                    }

                    override fun close() {
                        closed++
                    }
                }
            val updates = nativeAttachmentProgressFlow { feed }.toList()
            assertEquals(listOf(null, AttachmentTransferStateFfi.DOWNLOADING, null), updates.map { it?.phase })
            assertEquals(1, closed)
        }

    @Test
    fun phaseChangesAndRetryDeadlineAreNotThrottled() =
        runTest {
            val statuses =
                AttachmentTransferStateFfi.entries.map { mediaSendTransferStatus(phase = it) } +
                    listOf(
                        mediaSendTransferStatus(phase = AttachmentTransferStateFfi.RETRY_SCHEDULED, retryAt = 1u),
                        mediaSendTransferStatus(phase = AttachmentTransferStateFfi.RETRY_SCHEDULED, retryAt = 2u),
                    )
            val displayed = mutableListOf<NativeAttachmentProgress>()
            observeNativeAttachmentProgress(queuedStatusTransferFeed(statuses), nowNanos = { 0 }) { displayed += it }
            assertEquals(statuses.map { it.state }, displayed.map { it.phase })
            assertEquals(2uL, displayed.last().retryAt)
        }

    @Test
    fun byteThrottleRetainsSuppressedProgressForNextPhase() =
        runTest {
            val displayed = mutableListOf<NativeAttachmentProgress>()
            val statuses =
                listOf(
                    mediaSendTransferStatus(received = 1u),
                    mediaSendTransferStatus(received = 80u),
                    mediaSendTransferStatus(received = 20u),
                    mediaSendTransferStatus(phase = AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT, received = 40u),
                )
            observeNativeAttachmentProgress(queuedStatusTransferFeed(statuses), nowNanos = { 0 }) { displayed += it }
            assertEquals(listOf(1uL, 80uL), displayed.map { it.received })
            assertEquals(AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT, displayed.last().phase)
        }

    @Test
    fun cancellationDuringSubscriptionCreationReleasesObserver() =
        runTest {
            val opened = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val feed = queuedStatusTransferFeed(emptyList())
            val observer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    observeNativeAttachmentProgress(open = {
                        opened.complete(Unit)
                        release.await()
                        feed
                    }) {}
                }
            opened.await()
            observer.cancel()
            release.complete(Unit)
            observer.cancelAndJoin()
            assertEquals(1, feed.closes)
        }

    @Test
    fun observerFailureClosesSubscription() =
        runTest {
            val feed = queuedStatusTransferFeed(listOf(mediaSendTransferStatus()))
            runCatching { observeNativeAttachmentProgress(open = { feed }) { error("renderer stopped") } }
            assertEquals(1, feed.closes)
        }

    @Test
    fun presentationKeepsLocalAvailabilitySeparateFromNativeReady() {
        val ready = progress(AttachmentTransferStateFfi.READY)
        assertEquals(AttachmentTransferState.Resolving, present(AttachmentTransferState.Resolving, ready))
        val failed = progress(AttachmentTransferStateFfi.FAILED)
        assertEquals(AttachmentTransferState.Available, present(AttachmentTransferState.Available, failed))
        assertEquals(AttachmentTransferState.Failed, present(AttachmentTransferState.Remote, failed))
    }

    @Test
    fun passiveNativeObservationPreservesExplicitRecoveryAfterTrim() {
        listOf(
            AttachmentTransferStateFfi.UNAVAILABLE,
            AttachmentTransferStateFfi.NOT_REQUESTED,
            AttachmentTransferStateFfi.POLICY_BLOCKED,
        ).forEach { phase ->
            val displayed = present(AttachmentTransferState.NotRetained, progress(phase))
            assertEquals(AttachmentTransferState.NotRetained, displayed)
            assertFalse(shouldStartAttachmentDownload(displayed, true, 1uL, mine = false))
            assertTrue(canRequestAttachmentOpen(displayed, 1uL, mine = false))
        }
    }

    @Test
    fun nativeWorkAndFailuresRemainVisibleAfterTrim() {
        mapOf(
            AttachmentTransferStateFfi.DOWNLOADING to AttachmentTransferState.Downloading,
            AttachmentTransferStateFfi.FAILED to AttachmentTransferState.Failed,
            AttachmentTransferStateFfi.STORAGE_BLOCKED to AttachmentTransferState.StorageBlocked,
        ).forEach { (phase, expected) ->
            assertEquals(expected, present(AttachmentTransferState.NotRetained, progress(phase)))
        }
    }

    @Test
    fun everyNativePhaseHonorsHostAvailabilityAndCancelOwnership() {
        AttachmentTransferStateFfi.entries.forEach { phase ->
            val progress = progress(phase, received = 50u)
            assertEquals(AttachmentTransferState.Available, present(AttachmentTransferState.Available, progress))
            assertEquals(
                AttachmentTransferState.Downloading,
                present(AttachmentTransferState.Downloading, progress, AttachmentCancellationState.Pending),
            )
            if (phase == AttachmentTransferStateFfi.DOWNLOADING) {
                assertEquals(0.5f, progress.fraction)
            } else {
                assertNull(progress.fraction)
            }
        }
    }

    private fun progress(
        phase: AttachmentTransferStateFfi,
        received: ULong = 0u,
    ) = NativeAttachmentProgressReducer().update(mediaSendTransferStatus(phase = phase, received = received))

    private fun present(
        local: AttachmentTransferState,
        progress: NativeAttachmentProgress,
        cancel: AttachmentCancellationState = AttachmentCancellationState.None,
    ) = attachmentFilePresentationState(local, progress, cancel)
}
