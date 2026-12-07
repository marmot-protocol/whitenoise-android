package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
@Suppress("LargeClass") // Scenarios share one controller fixture; split by topic from a larger suite.
internal class ConversationSendRetryEditOrderIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun completedNativeAdmissionWithPendingPublicationDoesNotConfirmANewerRevision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>().also { it.complete(Unit) }
            val controller =
                nativeEditControllerWithStatus(
                    originalReturn,
                    { _, _, _, _, _ -> pendingLocalSend() },
                    { _, _, _ -> LocalSendStatusFfi.Completed(pendingLocalSend(listOf("pending-edit-id"))) },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("queued revision")
                applyNativeEditProjection(controller, token, "older accepted edit", "older-edit-id")
                settleNativePresentation()
                assertEquals("queued revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun terminalNativeEditRejectionRequiresADeliberateNewRetryToken() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>().also { it.complete(Unit) }
            val tokens = mutableListOf<String>()
            var statusReads = 0
            val controller =
                nativeEditControllerWithStatus(
                    originalReturn,
                    { _, _, _, text, token ->
                        assertEquals("retained revision", text)
                        tokens += token
                        pendingLocalSend(listOf("edit-${tokens.size}"))
                    },
                    { _, _, _ ->
                        statusReads += 1
                        if (statusReads == 1) {
                            LocalSendStatusFfi.Rejected
                        } else {
                            LocalSendStatusFfi.Queued("11".repeat(32))
                        }
                    },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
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
                assertEquals("retained revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun duplicatePendingEditSubmissionDoesNotInvalidateTheAcceptedEditorCallback() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val admissionReturn = CompletableDeferred<Unit>()
            var admissions = 0
            val controller =
                nativeEditController(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                ) { _, _, _, _, _ ->
                    admissions += 1
                    admissionReturn.await()
                    pendingLocalSend(listOf("edit-id"))
                }
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                val first = async(start = CoroutineStart.UNDISPATCHED) { controller.send("same revision") }
                controller.send("same revision")
                assertEquals(1, admissions)
                admissionReturn.complete(Unit)
                first.await()
                assertNull(controller.editingMessageId)
                assertEquals("same revision", controller.displayedText(controller.timeline.single().record))
            } finally {
                admissionReturn.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun olderNativeEditSuccessCannotDismissANewerUnadmittedRevision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val olderReturn = CompletableDeferred<Unit>()
            val newerReturn = CompletableDeferred<Unit>()
            val controller =
                nativeEditControllerWithStatus(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                    { _, _, _, text, _ ->
                        if (text == "older revision") {
                            olderReturn.await()
                            pendingLocalSend(listOf("older-edit-id"))
                        } else {
                            newerReturn.await()
                            throw MarmotKitException.Runtime("newer admission failed")
                        }
                    },
                    { _, _, _ -> null },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                val older = async(start = CoroutineStart.UNDISPATCHED) { controller.send("older revision") }
                val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer revision") }
                applyNativeEditProjection(controller, token, "older revision", "older-edit-id")
                olderReturn.complete(Unit)
                older.await()
                assertEquals(token, controller.editingMessageId)
                assertEquals("newer revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                newerReturn.complete(Unit)
                newer.await()
                settleNativePresentation()
                assertEquals(token, controller.editingMessageId)
                assertEquals("newer revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            } finally {
                olderReturn.complete(Unit)
                newerReturn.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun ambiguousNativeEditFailureCannotDiscardAnAuthoritativelyQueuedRevision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val controller =
                nativeEditController(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                ) { _, _, _, _, _ -> throw MarmotKitException.Runtime("acknowledgement unavailable") }
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("retained revision")
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                controller.discardFailedSend(controller.timeline.single())
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                assertEquals("retained revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(token, controller.editingMessageId)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    /** An edit failing after an account switch keeps the newer draft and the editor, with no toast shown. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun lateNativeEditFailureAfterAccountSwitchPreservesTheNewerDraftWithoutFeedback() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>().also { it.complete(Unit) }
            val editStarted = CompletableDeferred<Unit>()
            val editReturn = CompletableDeferred<Unit>()
            val state =
                appState(
                    additionalAccounts =
                        listOf(
                            AccountSummaryFfi("bob", "b".repeat(64), true, false, false, true, false),
                        ),
                )
            val controller =
                nativeEditControllerWithStatus(
                    originalReturn,
                    publisher = { account, _, _, _, _ ->
                        assertEquals(ACCOUNT_REF, account)
                        editStarted.complete(Unit)
                        editReturn.await()
                        throw MarmotKitException.Runtime("old account admission failed")
                    },
                    statusReader = { _, _, _ -> LocalSendStatusFfi.Queued("11".repeat(32)) },
                    state = state,
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                val edit = async { controller.send("retained revision") }
                editStarted.await()
                controller.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer draft"))
                val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
                assertTrue(state.setActiveAccount("bob", preloadPolicy = preload))
                controller.appState.setDraft("bob", GROUP_ID, TextFieldValue("other account draft"))
                editReturn.complete(Unit)
                edit.await()
                assertEquals("newer draft", controller.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals("other account draft", controller.appState.draftFor("bob", GROUP_ID))
                assertNull(controller.appState.toast)
                assertEquals(token, controller.editingMessageId)
            } finally {
                editReturn.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancellingReopenedEditorDispatchesTheSubmittedRevisionAfterOriginalConfirms() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val releaseOriginal = CompletableDeferred<Unit>()
            val publishedEdit = CompletableDeferred<Pair<String, String>>()
            var editCalls = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    textPublisher = { _, _, _, _ ->
                        releaseOriginal.await()
                        successfulSendSummary()
                    },
                    messageEditPublisher = { _, _, target, text ->
                        editCalls += 1
                        publishedEdit.complete(target to text)
                    },
                )

            try {
                controller.retryMembers()
                assertTrue(controller.canSendMessages)
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("original") }
                val optimisticMessage = controller.timeline.single()
                val clientToken = optimisticMessage.record.messageIdHex
                controller.beginMessageEdit(clientToken)
                controller.send("revision A")
                controller.beginMessageEdit(clientToken)

                releaseOriginal.complete(Unit)
                original.await()
                val handoffKey = "$ACCOUNT_REF|$GROUP_ID|$clientToken"
                assertTrue(appState.pendingMessageEditHandoff.hasSession(handoffKey))
                controller.cancelMessageEdit()
                assertFalse(appState.pendingMessageEditHandoff.hasSession(handoffKey))
                runCurrent()

                assertEquals(
                    CONFIRMED_MESSAGE_ID to "revision A",
                    withTimeout(5_000) { publishedEdit.await() },
                )
                controller.cancelMessageEdit()
                assertEquals(1, editCalls)
            } finally {
                releaseOriginal.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun switchingEditTargetsSettlesThePreviousPendingRevision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val releaseOriginal = CompletableDeferred<Unit>()
            val publishedEdit = CompletableDeferred<Pair<String, String>>()
            var editCalls = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    textPublisher = { _, _, _, _ ->
                        releaseOriginal.await()
                        successfulSendSummary()
                    },
                    messageEditPublisher = { _, _, target, text ->
                        editCalls += 1
                        publishedEdit.complete(target to text)
                    },
                )

            try {
                controller.retryMembers()
                assertTrue(controller.canSendMessages)
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("original") }
                val clientToken =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(clientToken)
                controller.send("revision A")
                controller.beginMessageEdit(clientToken)

                val otherMessageId = "b2".repeat(32)
                controller.beginMessageEdit(otherMessageId)
                assertEquals(otherMessageId, controller.editingMessageId)
                val handoffKey = "$ACCOUNT_REF|$GROUP_ID|$clientToken"
                assertTrue(appState.pendingMessageEditHandoff.hasSession(handoffKey))

                releaseOriginal.complete(Unit)
                original.await()
                runCurrent()
                assertEquals(
                    CONFIRMED_MESSAGE_ID to "revision A",
                    withTimeout(5_000) { publishedEdit.await() },
                )
                controller.cancelMessageEdit()
                assertNull(controller.editingMessageId)
                assertFalse(appState.pendingMessageEditHandoff.hasSession(handoffKey))
                assertEquals(1, editCalls)
            } finally {
                releaseOriginal.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("LongMethod") // One controller replacement must cover the original confirmation and queued edit.
    fun replacingControllerDispatchesTheSubmittedRevisionAfterOriginalConfirms() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val releaseOriginal = CompletableDeferred<Unit>()
            val publishedEdit = CompletableDeferred<Pair<String, String>>()
            var editCalls = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    textPublisher = { _, _, _, _ ->
                        releaseOriginal.await()
                        successfulSendSummary()
                    },
                    messageEditPublisher = { _, _, target, text ->
                        editCalls += 1
                        publishedEdit.complete(target to text)
                    },
                )
            var replacement: ConversationController? = null

            try {
                controller.retryMembers()
                assertTrue(controller.canSendMessages)
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("original") }
                val clientToken =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(clientToken)
                controller.send("revision A")
                controller.beginMessageEdit(clientToken)

                releaseOriginal.complete(Unit)
                original.await()
                val handoffKey = "$ACCOUNT_REF|$GROUP_ID|$clientToken"
                assertTrue(appState.pendingMessageEditHandoff.hasSession(handoffKey))

                controller.onCleared()
                val recreated =
                    ConversationController(
                        appState = appState,
                        initialGroup = group(),
                        initialMemberSnapshot = memberSnapshot(),
                        groupRosterReader = { _, _ -> authoritativeRoster() },
                    )
                replacement = recreated
                assertFalse(appState.pendingMessageEditHandoff.hasSession(handoffKey))
                recreated.cancelMessageEdit()
                runCurrent()

                assertEquals(
                    CONFIRMED_MESSAGE_ID to "revision A",
                    withTimeout(5_000) { publishedEdit.await() },
                )
                controller.onCleared()
                recreated.onCleared()
                assertEquals(1, editCalls)
            } finally {
                releaseOriginal.complete(Unit)
                clearAndAwaitConversationTestFixture(*listOfNotNull(controller, replacement).toTypedArray())
                Dispatchers.resetMain()
            }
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
            val first =
                controller.timeline
                    .single()
                    .record.messageIdHex
            controller.send("hello")
            val second =
                controller.timeline
                    .first { it.record.messageIdHex != first }
                    .record.messageIdHex
            val projection = projectedMessage(20uL, null, null).copy(clientToken = second)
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
            val chats = attachedChatsController(state, ACCOUNT_REF, chatListRow())
            val releaseParse = CompletableDeferred<MarkdownDocumentFfi>()
            val durablyAccepted = CompletableDeferred<Unit>()
            val nativeTokens =
                MarkdownDocumentFfi(
                    truncated = false,
                    blocks = listOf(MarkdownBlockFfi.Paragraph(inlines = emptyList())),
                    blankLinesBefore = ByteArray(1),
                )
            val lateLocalTokens =
                nativeTokens.copy(truncated = true)
            var publishCalls = 0
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    markdownParser = {
                        releaseParse.await()
                    },
                    textPublisher = { _, _, _, _ ->
                        successfulSendSummary().also { publishCalls += 1 }
                    },
                )
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.send(
                        "hello",
                        onDurablyAccepted = { durablyAccepted.complete(Unit) },
                    )
                }

            try {
                assertTrue("admission must beat parsing", durablyAccepted.isCompleted)
                val optimistic = controller.timeline.single().record
                applyProjection(
                    controller,
                    projectedMessage(optimistic.recordedAt, null, null).copy(
                        clientToken = optimistic.messageIdHex,
                        contentTokens = nativeTokens,
                    ),
                )
                assertNativeEcho(controller, nativeTokens)

                releaseParse.complete(lateLocalTokens)
                send.await()

                assertNativeEcho(controller, nativeTokens)
                chats.setChatListVisible(true)
                assertEquals(lateLocalTokens, chats.items.single().previewTokens)
                assertEquals(1, publishCalls)
            } finally {
                releaseParse.complete(lateLocalTokens)
                send.cancelAndJoin()
                controller.onCleared()
                state.attachChatsController(null)
                chats.onCleared()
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
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        releasePublish.await()
                        successfulSendSummary()
                    },
                )
            appState.attachConversationController(controller)
            val request =
                ConversationDictationSendRequest(
                    accountRef = ACCOUNT_REF,
                    groupIdHex = GROUP_ID,
                    expectedDraftRevision = appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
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
                    ConversationController(
                        appState = appState,
                        initialGroup = group(),
                        initialMemberSnapshot = memberSnapshot(),
                        textPublisher = { replyTarget, _, _, _ ->
                            assertEquals(REPLY_MESSAGE_ID, replyTarget)
                            throw failure
                        },
                    )
                controller.replyingTo = reply
                appState.attachConversationController(controller)
                val request =
                    ConversationDictationSendRequest(
                        accountRef = ACCOUNT_REF,
                        groupIdHex = GROUP_ID,
                        expectedDraftRevision = appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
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
}
