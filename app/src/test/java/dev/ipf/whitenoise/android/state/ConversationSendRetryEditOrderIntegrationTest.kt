package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Ordering of late native edit results, echoes and dictation replies against newer revisions (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationSendRetryEditOrderIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun completedNativeAdmissionWithPendingPublicationDoesNotConfirmANewerRevision() =
        runMainFixtureTest { fixture ->
            val controller =
                fixture.trackEdit(
                    publisher = { _, _, _, _, _ -> pendingLocalSend() },
                    statusReader = { _, _, _ ->
                        LocalSendStatusFfi.Completed(pendingLocalSend(listOf("pending-edit-id")))
                    },
                )
            val token = controller.sendAndBeginEdit()
            controller.send("queued revision")
            applyNativeEditProjection(controller, token, "older accepted edit", "older-edit-id")
            settleNativePresentation()
            controller.assertSole("queued revision", MessageStatus.Pending)
        }

    @Test
    fun terminalNativeEditRejectionRequiresADeliberateNewRetryToken() =
        runMainFixtureTest { fixture ->
            val tokens = mutableListOf<String>()
            var statusReads = 0
            val controller =
                fixture.trackEdit(
                    publisher = { _, _, _, text, token ->
                        assertEquals("retained revision", text)
                        tokens += token
                        pendingLocalSend(listOf("edit-${tokens.size}"))
                    },
                    statusReader = { _, _, _ ->
                        if (++statusReads == 1) LocalSendStatusFfi.Rejected else queuedNativeStatus()
                    },
                )
            val token = controller.sendAndBeginEdit()
            controller.send("retained revision")
            applyNativeEditProjection(controller, token, "retained revision", "edit-1")
            settleNativePresentation()
            assertEquals(MessageStatus.Failed, controller.soleTimelineStatus)
            applyNativeEditProjection(controller, token)
            assertEquals(MessageStatus.Failed, controller.soleTimelineStatus)
            controller.retryFailedSend(controller.timeline.single())
            settleNativePresentation()
            assertEquals(2, tokens.size)
            assertFalse(tokens[0] == tokens[1])
            controller.assertSole("retained revision", MessageStatus.Pending)
        }

    @Test
    fun duplicatePendingEditSubmissionDoesNotInvalidateTheAcceptedEditorCallback() =
        runMainFixtureTest { fixture ->
            val admissionReturn = CompletableDeferred<Unit>().also(fixture::releaseOnCleanup)
            var admissions = 0
            val controller =
                fixture.trackEdit { _, _, _, _, _ ->
                    admissions += 1
                    admissionReturn.await()
                    pendingLocalSend(listOf("edit-id"))
                }
            controller.sendAndBeginEdit()
            val first = async(start = CoroutineStart.UNDISPATCHED) { controller.send("same revision") }
            controller.send("same revision")
            assertEquals(1, admissions)
            admissionReturn.complete(Unit)
            first.await()
            assertNull(controller.editingMessageId)
            assertEquals("same revision", controller.soleDisplayedText())
        }

    @Test
    fun olderNativeEditSuccessCannotDismissANewerUnadmittedRevision() =
        runMainFixtureTest { fixture ->
            val olderReturn = CompletableDeferred<Unit>().also(fixture::releaseOnCleanup)
            val newerReturn = CompletableDeferred<Unit>().also(fixture::releaseOnCleanup)
            val controller =
                fixture.trackEdit(statusReader = { _, _, _ -> null }) { _, _, _, text, _ ->
                    if (text == "older revision") {
                        olderReturn.await()
                        pendingLocalSend(listOf("older-edit-id"))
                    } else {
                        newerReturn.await()
                        throw MarmotKitException.Runtime("newer admission failed")
                    }
                }
            val token = controller.sendAndBeginEdit()
            val older = async(start = CoroutineStart.UNDISPATCHED) { controller.send("older revision") }
            val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer revision") }
            applyNativeEditProjection(controller, token, "older revision", "older-edit-id")
            olderReturn.complete(Unit)
            older.await()
            assertEquals(token, controller.editingMessageId)
            controller.assertSole("newer revision", MessageStatus.Pending)
            newerReturn.complete(Unit)
            newer.await()
            settleNativePresentation()
            assertEquals(token, controller.editingMessageId)
            controller.assertSole("newer revision", MessageStatus.Failed)
        }

    @Test
    fun ambiguousNativeEditFailureCannotDiscardAnAuthoritativelyQueuedRevision() =
        runMainFixtureTest { fixture ->
            val controller =
                fixture.trackEdit { _, _, _, _, _ -> throw MarmotKitException.Runtime("acknowledgement unavailable") }
            val token = controller.sendAndBeginEdit()
            controller.send("retained revision")
            assertEquals(MessageStatus.Failed, controller.soleTimelineStatus)
            controller.discardFailedSend(controller.timeline.single())
            controller.assertSole("retained revision", MessageStatus.Pending)
            assertEquals(token, controller.editingMessageId)
        }

    @Test
    fun lateNativeEditFailureAfterAccountSwitchPreservesTheNewerDraftWithoutFeedback() =
        runMainFixtureTest { fixture ->
            val editGate = SendGate().also(fixture::releaseOnCleanup)
            val state = appState(additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()))
            val controller =
                fixture.trackEdit(state = state) { account, _, _, _, _ ->
                    assertEquals(ACCOUNT_REF, account)
                    editGate.pause()
                    throw MarmotKitException.Runtime("old account admission failed")
                }
            val token = controller.sendAndBeginEdit()
            val edit = async { controller.send("retained revision") }
            editGate.entered.await()
            controller.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer draft"))
            assertTrue(state.setActiveAccount("bob", preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION))
            controller.appState.setDraft("bob", GROUP_ID, TextFieldValue("other account draft"))
            editGate.open()
            edit.await()
            assertEquals("newer draft", controller.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("other account draft", controller.appState.draftFor("bob", GROUP_ID))
            assertNull(controller.appState.toast)
            assertEquals(token, controller.editingMessageId)
        }

    @Test
    fun cancellingReopenedEditorDispatchesTheSubmittedRevisionAfterOriginalConfirms() =
        runMainFixtureTest { fixture ->
            val scenario = startReopenedWireEdit(fixture)
            scenario.confirmOriginal()
            assertTrue(scenario.hasSession())
            scenario.controller.cancelMessageEdit()
            assertFalse(scenario.hasSession())
            assertRevisionAPublishedOnce(scenario)
            scenario.controller.cancelMessageEdit()
            assertEquals(1, scenario.editCalls())
        }

    @Test
    fun switchingEditTargetsSettlesThePreviousPendingRevision() =
        runMainFixtureTest { fixture ->
            val scenario = startReopenedWireEdit(fixture)
            val otherMessageId = "b2".repeat(32)
            scenario.controller.beginMessageEdit(otherMessageId)
            assertEquals(otherMessageId, scenario.controller.editingMessageId)
            assertTrue(scenario.hasSession())
            scenario.confirmOriginal()
            assertRevisionAPublishedOnce(scenario)
            scenario.controller.cancelMessageEdit()
            assertNull(scenario.controller.editingMessageId)
            assertFalse(scenario.hasSession())
            assertEquals(1, scenario.editCalls())
        }

    @Test
    fun replacingControllerDispatchesTheSubmittedRevisionAfterOriginalConfirms() =
        runMainFixtureTest { fixture ->
            val scenario = startReopenedWireEdit(fixture)
            scenario.confirmOriginal()
            assertTrue(scenario.hasSession())
            scenario.controller.onCleared()
            val recreated =
                fixture.track(
                    ConversationController(
                        scenario.appState,
                        group(),
                        memberSnapshot(),
                        groupRosterReader = { _, _ -> authoritativeRoster() },
                    ),
                )
            assertFalse(scenario.hasSession())
            recreated.cancelMessageEdit()
            assertRevisionAPublishedOnce(scenario)
            scenario.controller.onCleared()
            recreated.onCleared()
            assertEquals(1, scenario.editCalls())
        }

    @Test
    fun callerTokenReconcilesIdenticalOptimisticMessagesWithoutHeuristics() =
        runTest {
            val controller =
                ConversationController(
                    appState(),
                    group(),
                    memberSnapshot(),
                    textPublisher = { _, _, _, _ -> pendingLocalSend() },
                    clockMillis = { 20_000L },
                )
            controller.send("hello")
            val first = controller.soleTimelineMessageId
            controller.send("hello")
            val second =
                controller.timeline
                    .first { it.record.messageIdHex != first }
                    .record.messageIdHex
            val projection = projectedMessage(20uL).copy(clientToken = second)
            applyProjection(controller, projection)
            assertEquals(2, controller.timeline.size)
            assertTrue(controller.hasPending(first))
            assertFalse(controller.timeline.any { it.record.messageIdHex == second })
            applyProjection(controller, projection.copy(messageIdHex = "ee".repeat(32), clientToken = "another-caller"))
            assertTrue(controller.hasPending(first))
        }

    @Test
    fun nativeEchoWhileMarkdownIsBlockedKeepsCanonicalIdentityAndTokens() =
        runTest {
            val state = appState()
            val chats = attachedChatsController(state)
            val parseGate = ParseGate()
            val durablyAccepted = CompletableDeferred<Unit>()
            val nativeTokens = SendScenarioFixtures.styledMarkdown()
            val lateLocalTokens = nativeTokens.copy(truncated = true)
            var publishCalls = 0
            val controller =
                SendScenarioFixtures.parsedTextController(state, markdownParser = { parseGate.awaitDocument() }) {
                    _,
                    _,
                    _,
                    _,
                    ->
                    successfulSendSummary().also { publishCalls += 1 }
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.send("hello", onDurablyAccepted = { durablyAccepted.complete(Unit) })
                }
            try {
                assertTrue("admission must beat parsing", durablyAccepted.isCompleted)
                val optimistic = controller.soleTimelineRecord
                val echo =
                    projectedMessage(optimistic.recordedAt)
                        .copy(clientToken = optimistic.messageIdHex, contentTokens = nativeTokens)
                applyProjection(controller, echo)
                assertNativeEcho(controller, nativeTokens)
                parseGate.complete(lateLocalTokens)
                send.await()
                assertNativeEcho(controller, nativeTokens)
                chats.setChatListVisible(true)
                assertEquals(lateLocalTokens, chats.items.single().previewTokens)
                assertEquals(1, publishCalls)
            } finally {
                parseGate.complete(lateLocalTokens)
                send.cancelAndJoin()
                controller.onCleared()
                chats.detachFrom(state)
            }
        }

    @Test
    fun dictationPendingCallbackPrecedesDurableAcceptance() =
        runTest {
            val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("typed")) }
            val releasePublish = CompletableDeferred<Unit>()
            val settlements = mutableListOf<Boolean>()
            var pendingShown = 0
            val controller =
                textController(appState) { _, _, _, _ ->
                    releasePublish.await()
                    successfulSendSummary()
                }
            appState.attachConversationController(controller)
            val request =
                appState.dictationSendRequest(
                    expectedDraftText = "typed",
                    payload = "typed spoken",
                    onPendingShown = { pendingShown += 1 },
                    onTextSendSettled = settlements::add,
                )
            try {
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        appState.sendDictationTranscriptIfOriginUnchanged(request)
                    }
                assertEquals(1, pendingShown)
                assertEquals(MessageStatus.Pending, controller.soleTimelineStatus)
                assertTrue(settlements.isEmpty())
                assertFalse(send.isCompleted)
                releasePublish.complete(Unit)
                assertTrue(send.await())
                assertEquals(listOf(true), settlements)
            } finally {
                releasePublish.complete(Unit)
                appState.detachConversationController(controller)
            }
        }

    @Test
    fun rejectedAndUnknownDictationReplySendsRestoreTheCapturedReplyTarget() =
        runTest {
            listOf(relayRejectedFailure(), sendTimedOutFailure()).forEachIndexed { index, failure ->
                val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("typed")) }
                val settlements = mutableListOf<Boolean>()
                val reply = timelineAppMessage(REPLY_MESSAGE_ID)
                val controller =
                    textController(appState) { replyTarget, _, _, _ ->
                        assertEquals(REPLY_MESSAGE_ID, replyTarget)
                        throw failure
                    }.apply { replyingTo = reply }
                appState.attachConversationController(controller)
                val request =
                    appState.dictationSendRequest(
                        expectedDraftText = "typed",
                        payload = "spoken reply",
                        replyToMessageIdHex = REPLY_MESSAGE_ID,
                        onTextSendSettled = settlements::add,
                    )
                try {
                    assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(request))
                    assertEquals(reply, controller.replyingTo)
                    assertEquals(if (index == 0) listOf(false) else emptyList(), settlements)
                } finally {
                    appState.detachConversationController(controller)
                }
            }
        }

    private fun ConversationController.assertSole(
        text: String,
        status: MessageStatus,
    ) {
        assertEquals(text, soleDisplayedText())
        assertEquals(status, soleTimelineStatus)
    }

    private fun MainFixtureCleanup.trackEdit(
        state: WhiteNoiseAppState = appState(),
        statusReader: suspend (String, String, String) -> LocalSendStatusFfi? = { _, _, _ -> queuedNativeStatus() },
        publisher: PendingMessageEditPublisher,
    ) = track(nativeEditControllerWithStatus(publisher = publisher, statusReader = statusReader, state = state))

    private fun ConversationController.hasPending(id: String): Boolean {
        val pending = MessageStatus.Pending
        return timeline.any { it.record.messageIdHex == id && it.status == pending }
    }

    private suspend fun TestScope.startReopenedWireEdit(fixture: MainFixtureCleanup): ReopenedWireEdit {
        val releaseOriginal = CompletableDeferred<Unit>().also(fixture::releaseOnCleanup)
        val publishedEdit = CompletableDeferred<Pair<String, String>>()
        var editCalls = 0
        val appState = appState()
        val controller =
            fixture.track(
                wireEditController(appState, releaseOriginal) { _, _, target, text ->
                    editCalls += 1
                    publishedEdit.complete(target to text)
                },
            )
        controller.retryMembers()
        assertTrue(controller.canSendMessages)
        val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("original") }
        val token = controller.soleTimelineMessageId
        controller.beginMessageEdit(token)
        controller.send("revision A")
        controller.beginMessageEdit(token)
        val key = "$ACCOUNT_REF|$GROUP_ID|$token"
        return ReopenedWireEdit(appState, controller, original, releaseOriginal, publishedEdit, key) { editCalls }
    }

    private data class ReopenedWireEdit(
        val appState: WhiteNoiseAppState,
        val controller: ConversationController,
        val original: Deferred<Unit>,
        val releaseOriginal: CompletableDeferred<Unit>,
        val publishedEdit: CompletableDeferred<Pair<String, String>>,
        val handoffKey: String,
        val editCalls: () -> Int,
    ) {
        fun hasSession(): Boolean = appState.pendingMessageEditHandoff.hasSession(handoffKey)

        suspend fun confirmOriginal() {
            releaseOriginal.complete(Unit)
            original.await()
        }
    }

    private suspend fun TestScope.assertRevisionAPublishedOnce(scenario: ReopenedWireEdit) {
        runCurrent()
        assertEquals(CONFIRMED_MESSAGE_ID to "revision A", withTimeout(5_000) { scenario.publishedEdit.await() })
    }
}
