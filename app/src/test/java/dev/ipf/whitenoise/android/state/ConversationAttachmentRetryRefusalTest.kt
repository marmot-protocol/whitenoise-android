package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.ui.conversation.media.retryReaderLoad
import dev.ipf.whitenoise.android.ui.navigation.clearMainShellConversationOwnership
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationAttachmentRetryRefusalTest {
    /** A later Retry on file B supersedes viewer delivery, while file A still reports its own refused Retry. */
    @Test
    fun anotherAttachmentRetryDoesNotHideTheFirstRefusal() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val admission = OverlappingRetryAdmissions()
            val state = scriptedMediaSendAppState(Dispatchers.IO, admission.engine)
            val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                state.setAppInForeground(true)
                state.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID, dismissOpened = false)
                state.attachmentOpens.setDestination(AttachmentOpenDestination(ACCOUNT_REF, GROUP_ID, 1L))
                val first = controller.attachmentTransferState(CONFIRMED_MESSAGE_ID, 0, initiallyAvailable = false)
                controller.attachmentTransferState(CONFIRMED_MESSAGE_ID, 1, initiallyAvailable = false)
                controller.attachmentTransfers.cancel("$CONFIRMED_MESSAGE_ID#0", nativeActive = true)(true)
                controller.attachmentTransfers.cancel("$CONFIRMED_MESSAGE_ID#1", nativeActive = true)(true)
                assertEquals(AttachmentTransferState.Cancelled, first.value)

                var deliveredFirstFailure = false
                controller.performAttachmentUserAction(
                    CONFIRMED_MESSAGE_ID,
                    0,
                    first.value,
                    onAccepted = { error("The first admission must be refused") },
                    onFailure = { deliveredFirstFailure = true },
                )
                admission.firstStarted.await()
                admitSecondRetry(controller)
                admission.releaseFirst.countDown()
                state.attachmentUserActions.pendingRetries.first { it.isEmpty() }

                assertEquals(AttachmentTransferState.Failed, first.value)
                assertFalse(deliveredFirstFailure)
                assertNull(state.toast)
            } finally {
                admission.releaseFirst.countDown()
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** A later Retry fences the first viewer callback, while the first accepted Retry still settles its own Cancel. */
    @Test
    fun anotherAttachmentRetryDoesNotKeepTheFirstUnconfirmedCancellation() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val admission = OverlappingRetryAdmissions(acceptFirst = true)
            val state = scriptedMediaSendAppState(Dispatchers.IO, admission.engine)
            val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                state.setAppInForeground(true)
                state.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID, dismissOpened = false)
                state.attachmentOpens.setDestination(AttachmentOpenDestination(ACCOUNT_REF, GROUP_ID, 1L))
                controller.attachmentTransferState(CONFIRMED_MESSAGE_ID, 0, initiallyAvailable = false)
                controller.attachmentTransfers.cancel("$CONFIRMED_MESSAGE_ID#0", nativeActive = true)(false)
                val cancellation = controller.attachmentCancellationState(CONFIRMED_MESSAGE_ID, 0)
                assertEquals(AttachmentCancellationState.Unconfirmed, cancellation.value)

                var deliveredFirstAcceptance = false
                assertTrue(
                    controller.retryAttachmentTransfer(
                        CONFIRMED_MESSAGE_ID,
                        0,
                        onAccepted = { deliveredFirstAcceptance = true },
                        fenceAcrossAttachments = true,
                        onFailure = { throw AssertionError(it) },
                    ),
                )
                admission.firstStarted.await()
                admitSecondRetry(controller)
                assertEquals(AttachmentCancellationState.Unconfirmed, cancellation.value)
                admission.releaseFirst.countDown()
                state.attachmentUserActions.pendingRetries.first { it.isEmpty() }

                assertEquals(AttachmentCancellationState.None, cancellation.value)
                assertFalse(deliveredFirstAcceptance)
            } finally {
                admission.releaseFirst.countDown()
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** A reader's Retry starts a download that failed for good again, and reads the file only once that is admitted. */
    @Test
    fun readerRetryRestartsAFailedDownloadBeforeReloading() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val restarts = AtomicInteger()
            val state = scriptedMediaSendAppState(Dispatchers.IO, failedDownload(restarts))
            val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                state.setAppInForeground(true)
                state.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID, dismissOpened = false)
                state.attachmentOpens.setDestination(AttachmentOpenDestination(ACCOUNT_REF, GROUP_ID, 1L))
                val restartsAtReload = CompletableDeferred<Int>()

                retryReaderLoad(controller, CONFIRMED_MESSAGE_ID, 0) { restartsAtReload.complete(restarts.get()) }

                assertEquals(1, restartsAtReload.await())
                assertNull(state.toast)
            } finally {
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** A second tap while the first Retry waits to be accepted neither restarts again nor reads the failed file. */
    @Test
    fun readerRetryTappedTwiceReloadsOnceAfterTheRestartIsAccepted() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val admission = OverlappingRetryAdmissions(acceptFirst = true)
            val state = scriptedMediaSendAppState(Dispatchers.IO, admission.engine)
            val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                state.setAppInForeground(true)
                state.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID, dismissOpened = false)
                state.attachmentOpens.setDestination(AttachmentOpenDestination(ACCOUNT_REF, GROUP_ID, 1L))
                val reloads = AtomicInteger()

                retryReaderLoad(controller, CONFIRMED_MESSAGE_ID, 0) { reloads.incrementAndGet() }
                admission.firstStarted.await()
                retryReaderLoad(controller, CONFIRMED_MESSAGE_ID, 0) { reloads.incrementAndGet() }
                assertEquals("the failed file was read before the restart was accepted", 0, reloads.get())
                admission.releaseFirst.countDown()
                state.attachmentUserActions.pendingRetries.first { it.isEmpty() }

                assertEquals(1, reloads.get())
            } finally {
                admission.releaseFirst.countDown()
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Leaving the app before the restart is accepted keeps the reload, so the reader does not return to its error. */
    @Test
    fun readerRetryReloadsWhenItIsAcceptedInTheBackground() {
        assertReaderReloads(expected = 1) { it.setAppInForeground(false) }
    }

    /** Another account can be active before the shell replaces the destination, and the old reader must not reload. */
    @Test
    fun readerRetryIsDroppedOnceItsAccountIsNoLongerActive() {
        assertReaderReloads(expected = 0) { it.clearActiveAccountForPendingSetup(ACCOUNT_REF) }
    }

    /** Back clears the chat's route before the shell replaces the destination, and the old reader must not reload. */
    @Test
    fun readerRetryIsDroppedOnceItsChatWasLeft() {
        assertReaderReloads(expected = 0) { clearMainShellConversationOwnership(it) }
    }

    /** Taps Retry in a reader, runs [whileWaiting] before the restart is accepted, and counts the reloads. */
    private fun assertReaderReloads(
        expected: Int,
        whileWaiting: (WhiteNoiseAppState) -> Unit,
    ) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val admission = OverlappingRetryAdmissions(acceptFirst = true)
        val state = scriptedMediaSendAppState(Dispatchers.IO, admission.engine)
        val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
        try {
            applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
            state.setAppInForeground(true)
            state.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID, dismissOpened = false)
            state.conversationControllers.setOpenConversationRoute(ACCOUNT_REF, GROUP_ID)
            state.attachmentOpens.setDestination(AttachmentOpenDestination(ACCOUNT_REF, GROUP_ID, 1L))
            val reloads = AtomicInteger()

            retryReaderLoad(controller, CONFIRMED_MESSAGE_ID, 0) { reloads.incrementAndGet() }
            admission.firstStarted.await()
            whileWaiting(state)
            admission.releaseFirst.countDown()
            state.attachmentUserActions.pendingRetries.first { it.isEmpty() }

            assertEquals(expected, reloads.get())
        } finally {
            admission.releaseFirst.countDown()
            try {
                finishMediaFixture(controller, state)
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    /** MDK reports the file failed for good until it is asked to download it again, which [restarts] counts. */
    private fun failedDownload(restarts: AtomicInteger) =
        nativeBoundary { name, _ ->
            when (name) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "attachmentLocalAssets" -> listOf(localAssetFixture(null, 0u))
                "attachmentTransferSnapshot" -> {
                    val phase =
                        if (restarts.get() > 0) AttachmentTransferStateFfi.QUEUED else AttachmentTransferStateFfi.FAILED
                    AttachmentTransferSnapshotFfi(
                        listOf(AttachmentTransferStatusFfi("job", phase, null, 1u, 0u, null, null)),
                    )
                }
                "downloadAttachmentAgain" -> "new-job".also { restarts.incrementAndGet() }
                else -> error("Unexpected retry call: $name")
            }
        }

    private suspend fun admitSecondRetry(controller: ConversationController) {
        val accepted = CompletableDeferred<Unit>()
        assertTrue(
            controller.retryAttachmentTransfer(
                CONFIRMED_MESSAGE_ID,
                1,
                onAccepted = { accepted.complete(Unit) },
                fenceAcrossAttachments = true,
                onFailure = { accepted.completeExceptionally(it) },
            ),
        )
        accepted.await()
    }

    /** MDK admits the second file while the first is waiting, then settles the first as configured. */
    private class OverlappingRetryAdmissions(
        private val acceptFirst: Boolean = false,
    ) {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CountDownLatch(1)
        private val firstAdmitted = AtomicBoolean()
        private val secondAdmitted = AtomicBoolean()

        val engine =
            nativeBoundary { name, args ->
                when (name) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "attachmentLocalAssets" -> listOf(localAssetFixture(null, 0u))
                    "attachmentTransferSnapshot" -> {
                        val target = (args[2] as List<*>).single() as AttachmentLocalTargetFfi
                        val admitted = if (target.attachmentIndex == 0u) firstAdmitted.get() else secondAdmitted.get()
                        val phase =
                            if (admitted) {
                                AttachmentTransferStateFfi.QUEUED
                            } else {
                                AttachmentTransferStateFfi.CANCELLED
                            }
                        val status = AttachmentTransferStatusFfi("job", phase, null, 1u, 0u, null, null)
                        AttachmentTransferSnapshotFfi(listOf(status))
                    }
                    "downloadAttachmentAgain" -> {
                        val target = args[2] as AttachmentLocalTargetFfi
                        if (target.attachmentIndex == 0u) {
                            firstStarted.complete(Unit)
                            check(releaseFirst.await(5, TimeUnit.SECONDS)) { "The second admission did not finish" }
                            firstAdmitted.set(acceptFirst)
                            "first-job".takeIf { acceptFirst }
                        } else {
                            secondAdmitted.set(true)
                            "new-job"
                        }
                    }
                    else -> error("Unexpected retry call: $name")
                }
            }
    }
}
