package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Manual retry and cancellation before admission or during backoff, and their restored drafts (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationSendRetryCancellationIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun successfulManualRetryClearsTheDraftCapturedByTheInitialSend() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("retry me"))
            var attempts = 0
            val controller =
                textController(appState) { _, _, _, _ ->
                    attempts += 1
                    if (attempts == 1) throw MarmotKitException.Publish("relay rejected event")
                    successfulSendSummary()
                }
            appState.sendConversationText(controller, "retry me")
            assertEquals("retry me", appState.draftFor(GROUP_ID))
            controller.retryFailedSend(controller.timeline.single())
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
        }

    @Test
    fun ambiguousManualRetryStaysPendingAndCannotMintAnotherEvent() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                textController(appState) { _, _, _, _ ->
                    attempts += 1
                    when (attempts) {
                        1 -> throw MarmotKitException.Publish("relay rejected event")
                        else -> throw MarmotKitException.Publish("send event timed out")
                    }
                }
            appState.sendConversationText(controller, "retry once")
            controller.retryFailedSend(controller.timeline.single())
            assertEquals(2, attempts)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            controller.retryFailedSend(controller.timeline.single())
            assertEquals("a pending ambiguous retry must not publish again", 2, attempts)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun evictionDuringManualRetryRemovesTheBubbleAndMembership() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                textController(appState) { _, _, _, _ ->
                    attempts += 1
                    if (attempts == 1) throw MarmotKitException.Publish("relay rejected event")
                    throw IllegalStateException("GroupStateError::UseAfterEviction")
                }
            appState.sendConversationText(controller, "cannot retry")
            controller.retryFailedSend(controller.timeline.single())
            assertEquals(2, attempts)
            assertTrue(controller.timeline.isEmpty())
            assertFalse(controller.isSelfMember)
        }

    @Test
    fun successfulRetryFromReplacementControllerClearsTheInitiallyCapturedDraft() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("retry after navigation"))
            val failedController =
                textController(appState) { _, _, _, _ ->
                    throw MarmotKitException.Publish("relay rejected event")
                }
            appState.sendConversationText(failedController, "retry after navigation")
            assertEquals("retry after navigation", appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Failed, failedController.timeline.single().status)
            val replacementController = textController(appState) { _, _, _, _ -> successfulSendSummary() }
            replacementController.retryFailedSend(replacementController.timeline.single())
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Sent, replacementController.timeline.single().status)
        }

    @Test
    fun retryAdmissionWinsAgainstAStaleDiscardAction() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("discard while retrying"))
            val retryGate = SendGate()
            var attempts = 0
            val controller =
                textController(appState) { _, _, _, _ ->
                    attempts += 1
                    if (attempts == 1) throw MarmotKitException.Publish("relay rejected event")
                    retryGate.pause()
                    successfulSendSummary()
                }
            appState.sendConversationText(controller, "discard while retrying")
            val failedItem = controller.timeline.single()
            val retry = async { controller.retryFailedSend(failedItem) }
            retryGate.entered.await()
            val discard = async { controller.discardFailedSend(failedItem) }
            runCurrent()
            assertFalse(discard.isCompleted)
            retryGate.open()
            retry.await()
            discard.await()
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertEquals(CONFIRMED_MESSAGE_ID, controller.soleTimelineMessageId)
        }

    @Test
    fun cancellationBeforeAdmissionPreventsTextAndReplyPublication() =
        runTest {
            val appState = appState()
            val parseGate = ParseGate()
            val sendOrderGate = SendGate()
            var publishCalls = 0
            val controller =
                SendScenarioFixtures.parsedTextController(
                    appState = appState,
                    markdownParser = { parseGate.awaitDocument() },
                ) { _, _, _, _ ->
                    publishCalls += 1
                    successfulSendSummary()
                }
            controller.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            // Parsing is presentation-only: hold the actual admission order lock instead.
            val holder = holdTextSendOrder(appState, sendOrderGate)
            val send = async(start = CoroutineStart.UNDISPATCHED) { controller.send("cancel this reply") }
            try {
                withTimeout(5_000) { parseGate.started.await() }
                val pending = controller.soleTimelineRecord
                assertTrue(controller.deleteMessage(pending, presentFailure = false))
                assertTrue(controller.deleteMessage(pending, presentFailure = false))
                assertTrue(controller.timeline.isEmpty())
                // Admission must observe cancellation even if it resumes before the parser.
                sendOrderGate.open()
                holder.join()
                parseGate.complete()
                send.await()
                assertEquals(0, publishCalls)
                assertTrue(controller.timeline.isEmpty())
            } finally {
                sendOrderGate.open()
                parseGate.complete()
                send.cancelAndJoin()
                holder.cancelAndJoin()
                controller.onCleared()
            }
        }

    @Test
    fun cancellingBeforeAdmissionRestoresCapturedComposerDraft() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("cancel before admission"))
            val parseGate = ParseGate()
            val sendOrderGate = SendGate()
            var publishCalls = 0
            val controller =
                SendScenarioFixtures.parsedTextController(
                    appState = appState,
                    markdownParser = { parseGate.awaitDocument() },
                ) { _, _, _, _ ->
                    publishCalls += 1
                    successfulSendSummary()
                }
            val holder = holdTextSendOrder(appState, sendOrderGate)
            val send = async { appState.sendConversationText(controller, "cancel before admission") }
            try {
                withTimeout(5_000) { parseGate.started.await() }
                assertEquals(null, appState.draftFor(GROUP_ID))
                assertTrue(controller.deleteMessage(controller.soleTimelineRecord, presentFailure = false))
                parseGate.complete()
                sendOrderGate.open()
                holder.join()
                send.await()
                assertEquals(0, publishCalls)
                assertTrue(controller.timeline.isEmpty())
                assertEquals("cancel before admission", appState.draftFor(GROUP_ID))
            } finally {
                sendOrderGate.open()
                parseGate.complete()
                send.cancelAndJoin()
                holder.cancelAndJoin()
                controller.onCleared()
            }
        }

    @Test
    fun cancellingOfflineTextRetryRestoresDraftAndUnblocksNextSendWithoutBackoff() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("offline draft"))
            val firstFailed = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val controller =
                textController(appState) { _, _, _, text ->
                    published += text
                    if (text == "offline draft") {
                        firstFailed.complete(Unit)
                        throw MarmotKitException.Publish("connect relay failed")
                    }
                    successfulSendSummary()
                }
            val first = async { appState.sendConversationText(controller, "offline draft") }
            firstFailed.await()
            runCurrent()
            val pending = controller.soleTimelineRecord
            assertTrue(controller.deleteCapabilityFor(pending).canDeleteAtAll)
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertTrue(controller.deleteMessage(pending, presentFailure = false))
            val cancellationAtMs = testScheduler.currentTime
            val second = async { controller.send("next") }
            first.await()
            second.await()
            assertTrue(
                "cancelled retry held text order through backoff",
                testScheduler.currentTime - cancellationAtMs < SEND_RETRY_BACKOFF_MS,
            )
            assertEquals("offline draft", appState.draftFor(GROUP_ID))
            assertEquals(listOf("offline draft", "next"), published)
            assertEquals(1, controller.timeline.size)
            testScheduler.advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf("offline draft", "next"), published)
        }

    @Test
    fun replacementControllerCancellationWakesOriginalRetryBeforeBackoff() =
        runTest {
            val appState = appState()
            val firstFailed = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val original =
                textController(appState) { _, _, _, text ->
                    published += text
                    firstFailed.complete(Unit)
                    throw MarmotKitException.Publish("connect relay failed")
                }
            val first = async { original.send("offline") }
            firstFailed.await()
            runCurrent()
            val replacement =
                textController(appState) { _, _, _, text ->
                    published += text
                    successfulSendSummary()
                }
            assertTrue(replacement.deleteMessage(replacement.soleTimelineRecord, presentFailure = false))
            val cancellationAtMs = testScheduler.currentTime
            val second = async { replacement.send("next") }
            first.await()
            second.await()
            assertTrue(
                "replacement cancellation left original retry sleeping",
                testScheduler.currentTime - cancellationAtMs < SEND_RETRY_BACKOFF_MS,
            )
            assertEquals(listOf("offline", "next"), published)
            assertEquals(1, replacement.timeline.size)
        }

    @Test
    fun cancellingOfflineReplyDuringBackoffPreventsLaterAdmission() =
        runTest {
            val firstFailed = CompletableDeferred<Unit>()
            var publishCalls = 0
            val controller =
                textController { _, _, _, _ ->
                    publishCalls += 1
                    firstFailed.complete(Unit)
                    throw MarmotKitException.Publish("connect relay failed")
                }
            controller.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            val send = async { controller.send("offline reply") }
            firstFailed.await()
            runCurrent()
            assertTrue(controller.deleteMessage(controller.soleTimelineRecord, presentFailure = false))
            send.await()
            testScheduler.advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, publishCalls)
            assertTrue(controller.timeline.isEmpty())
        }

    @Test
    fun cancelledSendTombstonesStayBounded() =
        runTest {
            val appState = appState()
            val controller =
                textController(appState) { _, _, _, _ ->
                    throw MarmotKitException.Publish("relay rejected event")
                }
            repeat(70) { index ->
                controller.send("cancel failed send $index")
                controller.discardFailedSend(controller.timeline.single())
            }
            val phases = appState.optimisticSendPhases(ACCOUNT_REF, GROUP_ID)
            assertEquals(64, phases.size)
            assertTrue(phases.values.all { it == OptimisticSendPhase.CANCELLED })
        }

    @Test
    fun staleFailedActionUsesTheStableOptimisticKeyAfterRecordRefresh() =
        runTest {
            val appState = appState()
            val controller =
                textController(appState) { _, _, _, _ ->
                    throw MarmotKitException.Publish("relay rejected event")
                }
            controller.send("retry refresh")
            val captured = controller.timeline.single()
            val refreshed =
                captured.copy(record = captured.record.copy(messageIdHex = "00000000-0000-4000-8000-000000000001"))
            appState.optimisticMessages(ACCOUNT_REF, GROUP_ID)[captured.id] = refreshed
            assertTrue(
                controller
                    .deleteCapabilityFor(refreshed.record, optimisticKeyOverride = captured.id)
                    .canDeleteForEveryone,
            )
            controller.discardFailedSend(captured)
            assertTrue(controller.timeline.isEmpty())
        }

    @Test
    fun acceptedPendingAdmissionRejectsDeletionAndRetainsTheBubble() =
        runTest {
            val admissionGate = SendGate()
            val controller =
                textController { _, _, _, _ ->
                    admissionGate.pause()
                    pendingLocalSend()
                }
            val send = async(start = CoroutineStart.UNDISPATCHED) { controller.send("durably queued") }
            admissionGate.entered.await()
            val pending = controller.soleTimelineRecord
            val deletion = async { controller.deleteMessage(pending, presentFailure = false) }
            runCurrent()
            assertFalse(deletion.isCompleted)
            admissionGate.open()
            send.await()
            assertFalse(deletion.await())
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            val capability = controller.deleteCapabilityFor(controller.soleTimelineRecord)
            assertFalse(capability.canDeleteForEveryone)
            assertFalse(capability.canDeleteForMe)
        }
}
