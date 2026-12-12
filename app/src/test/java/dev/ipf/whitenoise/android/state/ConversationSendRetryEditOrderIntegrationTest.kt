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
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, _ -> pendingLocalSend() },
                        statusReader = { _, _, _ ->
                            LocalSendStatusFfi.Completed(pendingLocalSend(listOf("pending-edit-id")))
                        },
                    ),
                )
            val token = controller.sendAndBeginEdit()
            controller.send("queued revision")
            applyNativeEditProjection(controller, token, "older accepted edit", "older-edit-id")
            settleNativePresentation()
            assertEquals("queued revision", controller.soleDisplayedText())
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun terminalNativeEditRejectionRequiresADeliberateNewRetryToken() =
        runMainFixtureTest { fixture ->
            val tokens = mutableListOf<String>()
            var statusReads = 0
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, text, token ->
                            assertEquals("retained revision", text)
                            tokens += token
                            pendingLocalSend(listOf("edit-${tokens.size}"))
                        },
                        statusReader = { _, _, _ ->
                            statusReads += 1
                            if (statusReads == 1) LocalSendStatusFfi.Rejected else queuedNativeStatus()
                        },
                    ),
                )
            val token = controller.sendAndBeginEdit()
            controller.send("retained revision")
            applyNativeEditProjection(controller, token, "retained revision", "edit-1")
            settleNativePresentation()
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            applyNativeEditProjection(controller, token)
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            controller.retryFailedSend(controller.timeline.single())
            settleNativePresentation()
            assertEquals(2, tokens.size)
            assertFalse(tokens[0] == tokens[1])
            assertEquals("retained revision", controller.soleDisplayedText())
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun duplicatePendingEditSubmissionDoesNotInvalidateTheAcceptedEditorCallback() =
        runMainFixtureTest { fixture ->
            val admissionReturn = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(admissionReturn)
            var admissions = 0
            val controller =
                fixture.track(
                    nativeEditController { _, _, _, _, _ ->
                        admissions += 1
                        admissionReturn.await()
                        pendingLocalSend(listOf("edit-id"))
                    },
                )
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
            val olderReturn = CompletableDeferred<Unit>()
            val newerReturn = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(olderReturn)
            fixture.releaseOnCleanup(newerReturn)
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, text, _ ->
                            if (text == "older revision") {
                                olderReturn.await()
                                pendingLocalSend(listOf("older-edit-id"))
                            } else {
                                newerReturn.await()
                                throw MarmotKitException.Runtime("newer admission failed")
                            }
                        },
                        statusReader = { _, _, _ -> null },
                    ),
                )
            val token = controller.sendAndBeginEdit()
            val older = async(start = CoroutineStart.UNDISPATCHED) { controller.send("older revision") }
            val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer revision") }
            applyNativeEditProjection(controller, token, "older revision", "older-edit-id")
            olderReturn.complete(Unit)
            older.await()
            assertEquals(token, controller.editingMessageId)
            assertEquals("newer revision", controller.soleDisplayedText())
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            newerReturn.complete(Unit)
            newer.await()
            settleNativePresentation()
            assertEquals(token, controller.editingMessageId)
            assertEquals("newer revision", controller.soleDisplayedText())
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    @Test
    fun ambiguousNativeEditFailureCannotDiscardAnAuthoritativelyQueuedRevision() =
        runMainFixtureTest { fixture ->
            val controller =
                fixture.track(
                    nativeEditController { _, _, _, _, _ ->
                        throw MarmotKitException.Runtime("acknowledgement unavailable")
                    },
                )
            val token = controller.sendAndBeginEdit()
            controller.send("retained revision")
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            controller.discardFailedSend(controller.timeline.single())
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertEquals("retained revision", controller.soleDisplayedText())
            assertEquals(token, controller.editingMessageId)
        }

    /** An edit failing after an account switch keeps the newer draft and the editor, with no toast shown. */
    @Test
    fun lateNativeEditFailureAfterAccountSwitchPreservesTheNewerDraftWithoutFeedback() =
        runMainFixtureTest { fixture ->
            val editGate = SendGate()
            fixture.releaseOnCleanup(editGate)
            val state = appState(additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()))
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { account, _, _, _, _ ->
                            assertEquals(ACCOUNT_REF, account)
                            editGate.pause()
                            throw MarmotKitException.Runtime("old account admission failed")
                        },
                        state = state,
                    ),
                )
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
            scenario.releaseOriginal.complete(Unit)
            scenario.original.await()
            assertTrue(scenario.appState.pendingMessageEditHandoff.hasSession(scenario.handoffKey))
            scenario.controller.cancelMessageEdit()
            assertFalse(scenario.appState.pendingMessageEditHandoff.hasSession(scenario.handoffKey))
            runCurrent()
            assertEquals(CONFIRMED_MESSAGE_ID to "revision A", withTimeout(5_000) { scenario.publishedEdit.await() })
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
            assertTrue(scenario.appState.pendingMessageEditHandoff.hasSession(scenario.handoffKey))
            scenario.releaseOriginal.complete(Unit)
            scenario.original.await()
            runCurrent()
            assertEquals(CONFIRMED_MESSAGE_ID to "revision A", withTimeout(5_000) { scenario.publishedEdit.await() })
            scenario.controller.cancelMessageEdit()
            assertNull(scenario.controller.editingMessageId)
            assertFalse(scenario.appState.pendingMessageEditHandoff.hasSession(scenario.handoffKey))
            assertEquals(1, scenario.editCalls())
        }

    @Test
    fun replacingControllerDispatchesTheSubmittedRevisionAfterOriginalConfirms() =
        runMainFixtureTest { fixture ->
            val scenario = startReopenedWireEdit(fixture)
            scenario.releaseOriginal.complete(Unit)
            scenario.original.await()
            assertTrue(scenario.appState.pendingMessageEditHandoff.hasSession(scenario.handoffKey))
            scenario.controller.onCleared()
            val recreated =
                fixture.track(
                    ConversationController(
                        appState = scenario.appState,
                        initialGroup = group(),
                        initialMemberSnapshot = memberSnapshot(),
                        groupRosterReader = { _, _ -> authoritativeRoster() },
                    ),
                )
            assertFalse(scenario.appState.pendingMessageEditHandoff.hasSession(scenario.handoffKey))
            recreated.cancelMessageEdit()
            runCurrent()
            assertEquals(CONFIRMED_MESSAGE_ID to "revision A", withTimeout(5_000) { scenario.publishedEdit.await() })
            scenario.controller.onCleared()
            recreated.onCleared()
            assertEquals(1, scenario.editCalls())
        }

    /** Exact caller identity settles only its bubble even when text and timestamps are identical. */
    @Test
    fun callerTokenReconcilesIdenticalOptimisticMessagesWithoutHeuristics() =
        runTest {
            val controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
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
            assertTrue(
                controller.timeline.any {
                    it.record.messageIdHex == first && it.status == MessageStatus.Pending
                },
            )
            assertFalse(controller.timeline.any { it.record.messageIdHex == second })
            // An unrelated caller token with identical visible content must not consume the remaining bubble.
            applyProjection(controller, projection.copy(messageIdHex = "ee".repeat(32), clientToken = "another-caller"))
            assertTrue(
                controller.timeline.any {
                    it.record.messageIdHex == first && it.status == MessageStatus.Pending
                },
            )
        }

    /** An exact native caller-token echo wins over a late local parse and its stale optimistic record. */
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
                SendScenarioFixtures.parsedTextController(
                    appState = state,
                    markdownParser = { parseGate.awaitDocument() },
                ) { _, _, _, _ ->
                    successfulSendSummary().also { publishCalls += 1 }
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.send("hello", onDurablyAccepted = { durablyAccepted.complete(Unit) })
                }
            try {
                assertTrue("admission must beat parsing", durablyAccepted.isCompleted)
                val optimistic = controller.soleTimelineRecord
                applyProjection(
                    controller,
                    projectedMessage(optimistic.recordedAt).copy(
                        clientToken = optimistic.messageIdHex,
                        contentTokens = nativeTokens,
                    ),
                )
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

    /** Hands dictation back to Idle at optimistic publication, before transport settles. */
    @Test
    fun dictationPendingCallbackPrecedesDurableAcceptance() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("typed"))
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
                    onTextSendSettled = { settlements.add(it) },
                )
            try {
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        appState.sendDictationTranscriptIfOriginUnchanged(request)
                    }
                assertEquals(1, pendingShown)
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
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
            val failures =
                listOf(
                    MarmotKitException.Publish("relay rejected event"),
                    MarmotKitException.Publish("send event timed out"),
                )
            failures.forEachIndexed { index, failure ->
                val appState = appState()
                appState.setDraft(GROUP_ID, TextFieldValue("typed"))
                val settlements = mutableListOf<Boolean>()
                val reply = timelineAppMessage(REPLY_MESSAGE_ID)
                val controller =
                    textController(appState) { replyTarget, _, _, _ ->
                        assertEquals(REPLY_MESSAGE_ID, replyTarget)
                        throw failure
                    }
                controller.replyingTo = reply
                appState.attachConversationController(controller)
                val request =
                    appState.dictationSendRequest(
                        expectedDraftText = "typed",
                        payload = "spoken reply",
                        replyToMessageIdHex = REPLY_MESSAGE_ID,
                        onTextSendSettled = { settlements.add(it) },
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

    private suspend fun TestScope.startReopenedWireEdit(fixture: MainFixtureCleanup): ReopenedWireEdit {
        val releaseOriginal = CompletableDeferred<Unit>()
        fixture.releaseOnCleanup(releaseOriginal)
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
        val clientToken = controller.soleTimelineMessageId
        controller.beginMessageEdit(clientToken)
        controller.send("revision A")
        controller.beginMessageEdit(clientToken)
        return ReopenedWireEdit(
            appState = appState,
            controller = controller,
            original = original,
            releaseOriginal = releaseOriginal,
            publishedEdit = publishedEdit,
            handoffKey = "$ACCOUNT_REF|$GROUP_ID|$clientToken",
            editCalls = { editCalls },
        )
    }

    private data class ReopenedWireEdit(
        val appState: WhiteNoiseAppState,
        val controller: ConversationController,
        val original: Deferred<Unit>,
        val releaseOriginal: CompletableDeferred<Unit>,
        val publishedEdit: CompletableDeferred<Pair<String, String>>,
        val handoffKey: String,
        val editCalls: () -> Int,
    )
}
