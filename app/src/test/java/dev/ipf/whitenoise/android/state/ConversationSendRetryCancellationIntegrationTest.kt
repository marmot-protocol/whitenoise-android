package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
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
            val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("retry me")) }
            val controller = failFirstController(appState) { successfulSendSummary() }
            appState.sendConversationText(controller, "retry me")
            assertEquals("retry me", appState.draftFor(GROUP_ID))
            controller.retryFailedSend(controller.timeline.single())
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Sent, controller.soleTimelineStatus)
        }

    @Test
    fun ambiguousManualRetryStaysPendingAndCannotMintAnotherEvent() =
        runTest {
            var attempts = 0
            val appState = appState()
            val controller = failFirstController(appState, { attempts += 1 }) { throw sendTimedOutFailure() }
            appState.sendConversationText(controller, "retry once")
            controller.retryFailedSend(controller.timeline.single())
            assertEquals(2, attempts)
            assertEquals(MessageStatus.Pending, controller.soleTimelineStatus)
            controller.retryFailedSend(controller.timeline.single())
            assertEquals("a pending ambiguous retry must not publish again", 2, attempts)
            assertEquals(MessageStatus.Pending, controller.soleTimelineStatus)
        }

    @Test
    fun evictionDuringManualRetryRemovesTheBubbleAndMembership() =
        runTest {
            var attempts = 0
            val appState = appState()
            val controller =
                failFirstController(appState, { attempts += 1 }) {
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
            val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("retry after navigation")) }
            val failed = rejectingController(appState)
            appState.sendConversationText(failed, "retry after navigation")
            assertEquals("retry after navigation", appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Failed, failed.soleTimelineStatus)
            val replacement = textController(appState) { _, _, _, _ -> successfulSendSummary() }
            replacement.retryFailedSend(replacement.timeline.single())
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Sent, replacement.soleTimelineStatus)
        }

    @Test
    fun retryAdmissionWinsAgainstAStaleDiscardAction() =
        runTest {
            val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("discard while retrying")) }
            val retryGate = SendGate()
            val controller =
                failFirstController(appState) {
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
            assertEquals(MessageStatus.Sent, controller.soleTimelineStatus)
            assertEquals(CONFIRMED_MESSAGE_ID, controller.soleTimelineMessageId)
        }

    @Test
    fun cancellationBeforeAdmissionPreventsTextAndReplyPublication() =
        runTest {
            runPreAdmissionCancellation(
                setup = { _, c -> c.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID) },
                launchSend = { _, c -> async(start = CoroutineStart.UNDISPATCHED) { c.send("cancel this reply") } },
                onParsed = { _, c, sendOrderGate, parseGate, holder ->
                    val pending = c.soleTimelineRecord
                    assertTrue(c.cancelPendingMessage(pending))
                    assertTrue(c.cancelPendingMessage(pending))
                    assertTrue(c.timeline.isEmpty())
                    sendOrderGate.open()
                    holder.join()
                    parseGate.complete()
                },
            )
        }

    @Test
    fun cancellingBeforeAdmissionRestoresCapturedComposerDraft() =
        runTest {
            runPreAdmissionCancellation(
                setup = { s, _ -> s.setDraft(GROUP_ID, TextFieldValue("cancel before admission")) },
                launchSend = { s, c -> async { s.sendConversationText(c, "cancel before admission") } },
                onParsed = { s, c, sendOrderGate, parseGate, holder ->
                    assertEquals(null, s.draftFor(GROUP_ID))
                    assertTrue(c.cancelPendingMessage())
                    parseGate.complete()
                    sendOrderGate.open()
                    holder.join()
                },
                afterSend = { s -> assertEquals("cancel before admission", s.draftFor(GROUP_ID)) },
            )
        }

    @Test
    fun cancellingOfflineTextRetryRestoresDraftAndUnblocksNextSendWithoutBackoff() =
        runTest {
            val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("offline draft")) }
            val published = mutableListOf<String>()
            val (controller, first) =
                startOfflineFailure(appState, failWhen = { it == "offline draft" }, published = published) { c ->
                    appState.sendConversationText(c, "offline draft")
                }
            val pending = controller.soleTimelineRecord
            assertTrue(controller.deleteCapabilityFor(pending).canDeleteAtAll)
            assertEquals(null, appState.draftFor(GROUP_ID))
            assertTrue(controller.cancelPendingMessage(pending))
            assertNextSendUnblockedWithoutBackoff(first, controller, "cancelled retry held text order through backoff")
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
            val published = mutableListOf<String>()
            val (_, first) = startOfflineFailure(appState, published = published) { it.send("offline") }
            val replacement =
                textController(appState) { _, _, _, text -> successfulSendSummary().also { published += text } }
            assertTrue(replacement.cancelPendingMessage())
            assertNextSendUnblockedWithoutBackoff(
                first,
                replacement,
                "replacement cancellation left original retry sleeping",
            )
            assertEquals(listOf("offline", "next"), published)
            assertEquals(1, replacement.timeline.size)
        }

    @Test
    fun cancellingOfflineReplyDuringBackoffPreventsLaterAdmission() =
        runTest {
            val published = mutableListOf<String>()
            val (controller, send) =
                startOfflineFailure(
                    appState = appState(),
                    published = published,
                    setup = { it.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID) },
                ) { it.send("offline reply") }
            assertTrue(controller.cancelPendingMessage())
            send.await()
            testScheduler.advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, published.size)
            assertTrue(controller.timeline.isEmpty())
        }

    @Test
    fun cancelledSendTombstonesStayBounded() =
        runTest {
            val appState = appState()
            val controller = rejectingController(appState)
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
            val controller = rejectingController(appState)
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
            val deletion = async { controller.cancelPendingMessage(pending) }
            runCurrent()
            assertFalse(deletion.isCompleted)
            admissionGate.open()
            send.await()
            assertFalse(deletion.await())
            assertEquals(MessageStatus.Pending, controller.soleTimelineStatus)
            val capability = controller.deleteCapabilityFor(controller.soleTimelineRecord)
            assertFalse(capability.canDeleteForEveryone)
            assertFalse(capability.canDeleteForMe)
        }

    private fun rejectingController(state: WhiteNoiseAppState): ConversationController {
        val failure = relayRejectedFailure()
        return textController(state) { _, _, _, _ -> throw failure }
    }

    private fun failFirstController(
        appState: WhiteNoiseAppState,
        onAttempt: () -> Unit = {},
        onRetry: suspend () -> SendSummaryFfi,
    ): ConversationController {
        var attempts = 0
        return textController(appState) { _, _, _, _ ->
            onAttempt()
            if (++attempts == 1) throw relayRejectedFailure()
            onRetry()
        }
    }

    private suspend fun TestScope.startOfflineFailure(
        appState: WhiteNoiseAppState,
        failWhen: (String) -> Boolean = { true },
        published: MutableList<String>,
        setup: (ConversationController) -> Unit = {},
        trigger: suspend (ConversationController) -> Any?,
    ): Pair<ConversationController, Deferred<Any?>> {
        val firstFailed = CompletableDeferred<Unit>()
        val controller =
            textController(appState) { _, _, _, text ->
                published += text
                if (failWhen(text)) {
                    firstFailed.complete(Unit)
                    throw connectRelayFailure()
                }
                successfulSendSummary()
            }.also(setup)
        val job = async { trigger(controller) }
        firstFailed.await()
        runCurrent()
        return controller to job
    }

    private suspend fun TestScope.assertNextSendUnblockedWithoutBackoff(
        first: Deferred<*>,
        controller: ConversationController,
        message: String,
    ) {
        val cancellationAtMs = testScheduler.currentTime
        val second = async { controller.send("next") }
        first.await()
        second.await()
        assertTrue(message, testScheduler.currentTime - cancellationAtMs < SEND_RETRY_BACKOFF_MS)
    }

    private suspend fun TestScope.runPreAdmissionCancellation(
        setup: (WhiteNoiseAppState, ConversationController) -> Unit,
        launchSend: TestScope.(WhiteNoiseAppState, ConversationController) -> Deferred<Unit>,
        onParsed: suspend (WhiteNoiseAppState, ConversationController, SendGate, ParseGate, Deferred<Unit>) -> Unit,
        afterSend: (WhiteNoiseAppState) -> Unit = {},
    ) {
        val appState = appState()
        val parseGate = ParseGate()
        val sendOrderGate = SendGate()
        var publishCalls = 0
        val controller =
            SendScenarioFixtures.parsedTextController(appState, { parseGate.awaitDocument() }) { _, _, _, _ ->
                successfulSendSummary().also { publishCalls += 1 }
            }
        setup(appState, controller)
        val holder = holdTextSendOrder(appState, sendOrderGate)
        val send = launchSend(appState, controller)
        try {
            withTimeout(5_000) { parseGate.started.await() }
            onParsed(appState, controller, sendOrderGate, parseGate, holder)
            send.await()
            assertEquals(0, publishCalls)
            assertTrue(controller.timeline.isEmpty())
            afterSend(appState)
        } finally {
            sendOrderGate.open()
            parseGate.complete()
            send.cancelAndJoin()
            holder.cancelAndJoin()
            controller.onCleared()
        }
    }
}
