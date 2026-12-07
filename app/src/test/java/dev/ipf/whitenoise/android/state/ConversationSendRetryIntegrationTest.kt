package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/** Integration boundary for optimistic send state plus the shared relay retry policy (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // Scenarios share one controller fixture; split by topic from a larger suite.
internal class ConversationSendRetryIntegrationTest : ConversationSendRetryIntegrationFixture() {
    /** Native maintenance cannot delay a later send after fresh admission, readmission or committed retry. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("LongMethod") // Admission histories share the held native boundary and exact projection assertions.
    fun durableSendsSkipRecoveryWait() =
        runBlocking {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            try {
                for (history in AdmissionHistory.entries) {
                    val releaseRecovery = CompletableDeferred<Unit>()
                    val admitted = linkedMapOf<String, Pair<String, String>>()
                    val attempts = mutableListOf<String>()
                    var failure = history.initialFailure
                    val nativeType = MarmotInterface::class.java
                    val metadata =
                        Proxy.newProxyInstance(nativeType.classLoader, arrayOf(nativeType)) { proxy, method, args ->
                            when (val name = method.name.substringBefore('-')) {
                                "equals" -> proxy === args?.firstOrNull()
                                "hashCode" -> System.identityHashCode(proxy)
                                "toString" -> "durable-send-boundary"
                                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                                "localSendStatus" -> null
                                "sendTextWithClientToken" -> {
                                    attempts += args!![2] as String
                                    failure?.let {
                                        failure = null
                                        throw it
                                    }
                                    val token = args[3] as String
                                    val id = (if (admitted.isEmpty()) "c3" else "c5").repeat(32)
                                    admitted[token] = id to (args[2] as String)
                                    LocalSendAcceptanceFfi(token, id)
                                }
                                else -> error("Unexpected native call: $name")
                            }
                        } as MarmotInterface
                    val native =
                        object : MarmotInterface by metadata {
                            override suspend fun retryGroupConvergence(
                                accountRef: String,
                                groupIdHex: String,
                            ): SendSummaryFfi {
                                releaseRecovery.await()
                                return pendingLocalSend()
                            }
                        }
                    val state = appState(initialMarmotRuntime = AppMarmotRuntime("test", native))
                    val noLines = ByteArray(0)
                    val ast = MarkdownDocumentFfi(blocks = emptyList(), truncated = false, blankLinesBefore = noLines)
                    val controller =
                        ConversationController(
                            appState = state,
                            initialGroup = group(),
                            initialMemberSnapshot = memberSnapshot(),
                            markdownParser = { ast },
                            customEmojiReader = { emptyList() },
                        )
                    try {
                        withTimeout(5_000) {
                            controller.send("first")
                            if (history != AdmissionHistory.FRESH) {
                                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                                if (history == AdmissionHistory.COMMITTED_UNPUBLISHED) {
                                    val failed = controller.timeline.single().record
                                    val committed =
                                        projectedMessage(failed.recordedAt, null, null, sourceMessageIdHex = null)
                                            .copy(plaintext = "first")
                                    applyProjection(controller, committed)
                                    admitted[failed.messageIdHex] = committed.messageIdHex to "first"
                                    assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                                }
                                controller.retryFailedSend(controller.timeline.single())
                            }
                            controller.send("second")
                        }
                        assertEquals(history.expectedAttempts, attempts)
                        assertEquals(listOf("first", "second"), admitted.values.map { it.second })
                        assertEquals(2, admitted.keys.toSet().size)
                        // A committed retry hands its optimistic row to the native ID for one drawn frame.
                        repeat(4) {
                            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                        }
                        val pendingStatuses = controller.timeline.map { it.status }
                        assertEquals(listOf(MessageStatus.Pending, MessageStatus.Pending), pendingStatuses)
                        admitted.entries.forEachIndexed { index, (token, message) ->
                            applyProjection(
                                controller,
                                projectedMessage((index + 1).toULong(), null, null).copy(
                                    messageIdHex = message.first,
                                    sourceMessageIdHex = (if (index == 0) "d4" else "d6").repeat(32),
                                    clientToken = token,
                                    plaintext = message.second,
                                ),
                            )
                        }
                        // Native ID handoff preserves a drawn frame before publishing later projections.
                        repeat(4) {
                            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
                        }
                        val publishedRows = controller.timeline
                        val publishedIds = publishedRows.map { it.record.messageIdHex }.toSet()
                        assertEquals(admitted.values.map { it.first }.toSet(), publishedIds)
                        assertEquals(listOf(MessageStatus.Sent, MessageStatus.Sent), publishedRows.map { it.status })
                    } finally {
                        releaseRecovery.complete(Unit)
                        clearAndAwaitConversationTestFixture(controller)
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun acceptedPendingClearsTheCapturedComposerDraft() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("queued safely"))
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        assertEquals(null, appState.draftFor(GROUP_ID))
                        SendSummaryFfi(
                            published = 0u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            appState.sendConversationText(controller, "queued safely")

            assertEquals(null, appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun acceptedPendingProjectionSettlesTheExactOptimisticChatListEntry() =
        runTest {
            val appState = appState()
            val chatsController =
                attachedChatsController(
                    appState = appState,
                    accountRef = ACCOUNT_REF,
                    row = chatListRow(),
                )
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        SendSummaryFfi(
                            published = 0u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send("hello")
            chatsController.setChatListVisible(true)
            val optimisticMessageId =
                controller.timeline
                    .single()
                    .record.messageIdHex
            val optimisticPreview =
                chatsController.items
                    .single()
                    .projection
                    ?.lastMessage
            assertEquals(optimisticMessageId, optimisticPreview?.messageIdHex)
            assertEquals(
                ChatListMessageDeliveryStateFfi.PENDING,
                optimisticPreview?.deliveryState,
            )

            chatsController.setChatListVisible(false)
            applyProjection(
                controller,
                projectedMessage(
                    recordedAt = 20uL,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                ),
            )
            chatsController.setChatListVisible(true)

            val confirmedPreview =
                chatsController.items
                    .single()
                    .projection
                    ?.lastMessage
            assertEquals(CONFIRMED_MESSAGE_ID, confirmedPreview?.messageIdHex)
            assertEquals(
                ChatListMessageDeliveryStateFfi.DELIVERED,
                confirmedPreview?.deliveryState,
            )
        }

    /** An accepted-pending send settles the projection that arrived before the send returned. */
    @Test
    fun acceptedPendingSendReturnSettlesAProjectionThatArrivedFirst() =
        runTest {
            val appState = appState()
            val chatsController =
                ChatsController(
                    appState = appState,
                    initialAccountRef = ACCOUNT_REF,
                    memberSnapshotLoader = { _, _ -> emptyList() },
                )
            appState.attachChatsController(chatsController)
            chatsController.setChatListVisible(false)
            chatsController.applyChatListRow(chatListRow())
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        controller.testApplyLiveTimelineChanges(
                            listOf(
                                TimelineMessageChangeFfi.Upsert(
                                    trigger = TimelineUpdateTriggerFfi.NEW_MESSAGE,
                                    message =
                                        projectedMessage(
                                            recordedAt = 20uL,
                                            retentionSeconds = null,
                                            retentionExpiresAt = null,
                                        ),
                                ),
                            ),
                        )
                        SendSummaryFfi(
                            published = 0u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send("hello")
            chatsController.setChatListVisible(true)

            val confirmedPreview =
                chatsController.items
                    .single()
                    .projection
                    ?.lastMessage
            assertEquals(CONFIRMED_MESSAGE_ID, confirmedPreview?.messageIdHex)
            assertEquals(
                ChatListMessageDeliveryStateFfi.DELIVERED,
                confirmedPreview?.deliveryState,
            )
        }

    @Test
    fun sameSecondIncomingSubscriptionOwnsFirstReturnFrameAndRejectsLateSentEcho() =
        runTest {
            val appState = appState()
            val chatsController =
                attachedChatsController(
                    appState = appState,
                    accountRef = ACCOUNT_REF,
                    row = chatListRow(),
                )
            val conversationController = acceptedPendingConversationController(appState)

            conversationController.send("hello")
            val sentRow = sentChatListRow()
            val incomingMessageId = "0a".repeat(32)
            val incomingRow = incomingChatListRow(sentRow, incomingMessageId)

            chatsController.applyNewLastMessage(incomingRow)
            chatsController.setChatListVisible(true)
            assertIncomingOwnsChatListProjection(chatsController, incomingMessageId)

            chatsController.setChatListVisible(false)
            chatsController.applyNewLastMessage(sentRow)
            chatsController.setChatListVisible(true)
            assertIncomingOwnsChatListProjection(chatsController, incomingMessageId)
        }

    @Test
    fun acceptedPendingSeparatesOptimisticAndDurableAcceptanceCallbacks() =
        runTest {
            val callbacks = mutableListOf<String>()
            lateinit var controller: ConversationController
            var acceptedPresentationId: String? = null
            controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        assertEquals(listOf("presentation", "optimistic"), callbacks)
                        SendSummaryFfi(
                            published = 0u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send(
                text = "hello",
                onPresentationAccepted = { id ->
                    assertEquals("The exact row is already published", id, controller.timeline.single().presentationId)
                    assertEquals(
                        "hello",
                        controller.timeline
                            .single()
                            .record.plaintext,
                    )
                    acceptedPresentationId = id
                    callbacks += "presentation"
                },
                onAccepted = { callbacks += "optimistic" },
                onDurablyAccepted = { callbacks += "durable" },
            )

            assertEquals(listOf("presentation", "optimistic", "durable"), callbacks)
            assertEquals(acceptedPresentationId, controller.timeline.single().presentationId)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun optimisticRetentionHintSurvivesPendingToSentWithoutStartingTheCountdown() =
        runTest {
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(disappearingMessageSecs = 30uL),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        val pending = controller.timeline.single()
                        assertEquals(MessageStatus.Pending, pending.status)
                        assertEquals(30uL, pending.retentionAtSendSeconds)
                        assertEquals(null, pending.record.retentionSeconds)
                        assertEquals(null, pending.record.retentionExpiresAt)
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send("hello")

            val sent = controller.timeline.single()
            assertEquals(MessageStatus.Sent, sent.status)
            assertEquals(30uL, sent.retentionAtSendSeconds)
            assertEquals(null, sent.record.retentionSeconds)
            assertEquals(null, sent.record.retentionExpiresAt)
        }

    /** The send-time retention hint survives its projection and a page refresh while MDK's expiry is pending. */
    @Test
    fun retentionHintSurvivesProjectionAndPageRefreshWhileExpiryIsPending() =
        runTest {
            val recordedAt = (System.currentTimeMillis() / 1_000L).toULong()
            val waitingProjection =
                projectedMessage(
                    recordedAt = recordedAt,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                )
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(disappearingMessageSecs = 30uL),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        controller.testApplyLiveTimelineChanges(
                            listOf(
                                TimelineMessageChangeFfi.Upsert(
                                    trigger = TimelineUpdateTriggerFfi.NEW_MESSAGE,
                                    message = waitingProjection,
                                ),
                            ),
                        )
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send("hello")
            assertEquals(30uL, controller.timeline.single().retentionAtSendSeconds)

            controller.testRefreshCurrentTimeline(ACCOUNT_REF) {
                TimelinePageFfi(
                    messages = listOf(waitingProjection),
                    hasMoreBefore = false,
                    hasMoreAfter = false,
                )
            }
            assertEquals(30uL, controller.timeline.single().retentionAtSendSeconds)
        }

    @Test
    fun ambiguousTimeoutAfterLocalProjectionCompletesDurableAcceptanceWithoutRepublishing() =
        runTest {
            val appState = appState()
            val callbacks = mutableListOf<String>()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        val optimisticRecordedAt =
                            controller.timeline
                                .single()
                                .record.recordedAt
                        applyProjection(
                            controller,
                            projectedMessage(
                                recordedAt = optimisticRecordedAt,
                                retentionSeconds = null,
                                retentionExpiresAt = null,
                                sourceMessageIdHex = null,
                            ),
                        )
                        throw MarmotKitException.Publish("send event timed out")
                    },
                )

            controller.send(
                text = "hello",
                onAccepted = { callbacks += "optimistic" },
                onDurablyAccepted = { callbacks += "durable" },
            )

            assertEquals(1, attempts)
            assertEquals(listOf("optimistic", "durable"), callbacks)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertEquals(null, appState.toast)
        }

    @Test
    fun ambiguousSendTimeoutStaysPendingAndSilentWithoutResending() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        throw MarmotKitException.Publish("send event timed out")
                    },
                )

            controller.send("hello")

            assertEquals(1, attempts)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertEquals(null, appState.toast)
        }

    @Test
    fun sendStaysPendingAcrossRepeatedConnectFailuresUntilAccepted() =
        runTest {
            val appState = appState()
            val acceptingAttempt = 4
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                        if (attempts < acceptingAttempt) {
                            throw MarmotKitException.Publish("connect relay failed")
                        }
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send("hello")

            assertEquals(acceptingAttempt, attempts)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertEquals(null, appState.toast)
        }

    @Test
    fun pendingConnectRetryReleasesTheConversationCommitLockDuringBackoff() =
        runTest {
            val appState = appState()
            val firstAttemptStarted = CompletableDeferred<Unit>()
            val allowRetryToSucceed = CompletableDeferred<Unit>()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        if (attempts == 1) {
                            firstAttemptStarted.complete(Unit)
                            throw MarmotKitException.Publish("connect relay failed")
                        }
                        allowRetryToSucceed.await()
                        successfulSendSummary()
                    },
                )

            val send = async { controller.send("hello") }
            firstAttemptStarted.await()
            val otherCommitCompleted = CompletableDeferred<Unit>()
            val otherCommit =
                async {
                    appState.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) {
                        otherCommitCompleted.complete(Unit)
                    }
                }
            yield()

            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertTrue(
                "an offline send must release the group commit lock before retry backoff",
                otherCommitCompleted.isCompleted,
            )

            allowRetryToSucceed.complete(Unit)
            otherCommit.await()
            send.await()
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
        }

    @Test
    fun pendingConnectRetryKeepsALaterTextSendBehindTheEarlierMessage() =
        runBlocking {
            val attempts = mutableListOf<String>()
            val firstAttemptStarted = CompletableDeferred<Unit>()
            var firstAttempts = 0
            val controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, text ->
                        attempts += text
                        if (text == "first") {
                            firstAttempts += 1
                            if (firstAttempts == 1) {
                                firstAttemptStarted.complete(Unit)
                                throw MarmotKitException.Publish("connect relay failed")
                            }
                        }
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf(if (text == "first") "11".repeat(32) else "22".repeat(32)),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            val first = async { controller.send("first") }
            firstAttemptStarted.await()
            val second = async { controller.send("second") }
            delay(SEND_RETRY_BACKOFF_MS / 4)

            assertEquals(
                "a later text must not publish while the earlier text is backing off",
                listOf("first"),
                attempts,
            )

            first.await()
            second.await()
            assertEquals(listOf("first", "first", "second"), attempts)
        }

    @Test
    fun sendRetriesConnectFailureThenCommitsOneSentTimelineRow() =
        runTest {
            var attempts = 0
            var accepted = 0
            val controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { replyTarget, account, groupIdHex, text ->
                        attempts += 1
                        assertEquals(null, replyTarget)
                        assertEquals(ACCOUNT_REF, account)
                        assertEquals(GROUP_ID, groupIdHex)
                        assertEquals("hello", text)
                        if (attempts == 1) {
                            throw MarmotKitException.Publish("connect relay failed")
                        }
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )

            controller.send(" hello ") { accepted += 1 }

            assertEquals(2, attempts)
            assertEquals(1, accepted)
            assertEquals(listOf(CONFIRMED_MESSAGE_ID), controller.timeline.map { it.record.messageIdHex })
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertEquals(
                "hello",
                controller.timeline
                    .single()
                    .record.plaintext,
            )
            assertFalse(
                controller.timeline.any {
                    it.status == MessageStatus.Pending || it.status == MessageStatus.Failed
                },
            )
        }

    /** A message MDK refuses to edit gets its original text back, says why, and offers no Retry that cannot work. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun aMessageMdkWillNotEditGetsItsOriginalTextBack() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val releaseOriginal = CompletableDeferred<Unit>()
            val refused = CompletableDeferred<Unit>()
            val state = appState()
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    textPublisher = { _, _, _, _ ->
                        releaseOriginal.await()
                        successfulSendSummary()
                    },
                    messageEditPublisher = { _, _, _, _ ->
                        refused.complete(Unit)
                        throw MarmotKitException.InvalidEditTarget()
                    },
                )
            try {
                controller.retryMembers()
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("original") }
                val pending = controller.timeline.single()
                controller.beginMessageEdit(pending.record.messageIdHex)
                controller.send("revision")
                releaseOriginal.complete(Unit)
                original.await()
                withTimeout(5_000) { refused.await() }
                runCurrent()

                val shown = controller.timeline.single()
                assertEquals("the refused revision is still shown", "original", controller.displayedText(shown.record))
                assertEquals("a Retry that can never succeed was offered", MessageStatus.Sent, shown.status)
                assertEquals(AppText.Resource(R.string.error_message_not_editable), state.toast?.detail)
            } finally {
                releaseOriginal.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    /** A pending edit MDK refuses as not editable closes the editor, instead of repeating the refusal on every Send. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun aPendingEditMdkWillNotAcceptClosesTheEditor() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = appState()
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    pendingMessageEditPublisher = { _, _, _, _, _ -> throw MarmotKitException.InvalidEditTarget() },
                    messageEditPublisher = { _, _, _, _ -> error("retained native original must keep ordering") },
                )
            try {
                controller.retryMembers()
                applyProjection(
                    controller,
                    projectedMessage(5uL, null, null).copy(clientToken = "retained-original-token"),
                )
                controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
                controller.send("revision")

                assertNull("the editor stayed open on a message that can never be edited", controller.editingMessageId)
                assertEquals(AppText.Resource(R.string.error_message_not_editable), state.toast?.detail)
                assertFalse(controller.timeline.any { it.status == MessageStatus.Failed })
                val shown = controller.timeline.single()
                assertEquals("the refused revision is still shown", "hello", controller.displayedText(shown.record))
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    /** A retry that publishes retires the failure notice its own first attempt raised (#2666). */
    @Test
    fun successfulRetryDismissesItsStaleFailureNotice() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        if (attempts == 1) throw MarmotKitException.Publish("signer rejected event")
                        successfulSendSummary()
                    },
                )

            appState.sendConversationText(controller, "retry me")
            assertNotNull("the first failure must be reported", appState.toast)

            controller.retryFailedSend(controller.timeline.single())

            assertNull("a recovered send must not keep claiming it failed", appState.toast)
        }

    /** Reaching the durable accepted-pending state counts as recovery for the same notice. */
    @Test
    fun acceptedPendingRetryDismissesItsStaleFailureNotice() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        if (attempts == 1) throw MarmotKitException.Publish("signer rejected event")
                        successfulSendSummary().copy(
                            published = 0u,
                            acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        )
                    },
                )

            appState.sendConversationText(controller, "accept me")
            assertNotNull(appState.toast)

            controller.retryFailedSend(controller.timeline.single())

            assertNull(appState.toast)
        }

    /** A retry that fails again keeps current failure feedback on screen. */
    @Test
    fun failedRetryKeepsTheCurrentFailureNotice() =
        runTest {
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ -> throw MarmotKitException.Publish("signer rejected event") },
                )

            appState.sendConversationText(controller, "keep failing")
            controller.retryFailedSend(controller.timeline.single())

            assertNotNull("a still-failing send must keep its error", appState.toast)
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /** Recovery retires only its own notice, never a newer unrelated one. */
    @Test
    fun recoveryLeavesANewerUnrelatedNoticeAlone() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        if (attempts == 1) throw MarmotKitException.Publish("signer rejected event")
                        successfulSendSummary()
                    },
                )

            appState.sendConversationText(controller, "retry me")
            appState.present(R.string.toast_group_updated)
            val unrelated = appState.toast

            controller.retryFailedSend(controller.timeline.single())

            assertEquals("an unrelated notice must survive another send's recovery", unrelated, appState.toast)
        }

    /** A recovery in one conversation cannot dismiss another conversation's failure. */
    @Test
    fun recoveryDoesNotDismissAnotherConversationsFailure() =
        runTest {
            val appState = appState()
            val failing =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ -> throw MarmotKitException.Publish("signer rejected event") },
                )
            val recovering =
                ConversationController(
                    appState = appState,
                    initialGroup = group().copy(groupIdHex = OTHER_GROUP_ID),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ -> successfulSendSummary() },
                )

            appState.sendConversationText(failing, "this one failed")
            val failureNotice = appState.toast
            assertNotNull(failureNotice)

            appState.sendConversationText(recovering, "this one worked")

            assertEquals("another chat's failure is still true", failureNotice, appState.toast)
        }

    /** The bubble and reply consumption precede the caller callbacks, which precede admission and acceptance. */
    @Test
    fun firstSendRunsPresentationCallbacksBeforeAdmissionAndDurableAcceptance() =
        runTest {
            val appState = appState()
            val events = mutableListOf<String>()
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { replyTarget, _, _, text ->
                        events += "publish:$replyTarget:$text"
                        successfulSendSummary()
                    },
                )
            controller.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)

            controller.send(
                text = "  ordered  ",
                onAccepted = { events += "accepted" },
                onTerminalFailure = { events += "terminal" },
                onPresentationAccepted = { key ->
                    val row = controller.timeline.single()
                    assertEquals(key, row.id)
                    assertEquals("ordered", row.record.plaintext)
                    assertEquals(MessageStatus.Pending, row.status)
                    assertNull("the reply is consumed before the caller hears of the bubble", controller.replyingTo)
                    events += "presented"
                },
                onDurablyAccepted = { events += "durable" },
            )

            assertEquals(listOf("presented", "accepted", "publish:$REPLY_MESSAGE_ID:ordered", "durable"), events)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertTrue(controller.optimisticSendPhases.isEmpty())
        }

    /** A definite first-send failure keeps a Failed row and reports it before the terminal callback runs. */
    @Test
    fun definiteFirstSendFailureReportsBeforeTheTerminalCallback() =
        runTest {
            val appState = appState()
            val events = mutableListOf<String>()
            lateinit var controller: ConversationController
            var presentedKey: String? = null
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        events += "publish"
                        throw MarmotKitException.Publish("relay rejected event")
                    },
                )

            controller.send(
                text = "fails",
                onAccepted = { events += "accepted" },
                onTerminalFailure = {
                    assertNotNull("the failure notice precedes the terminal callback", appState.toast)
                    assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                    events += "terminal"
                },
                onPresentationAccepted = { presentedKey = it },
                onDurablyAccepted = { events += "durable" },
            )

            assertEquals(listOf("accepted", "publish", "terminal"), events)
            val failed = controller.timeline.single()
            assertEquals("the failed row keeps the optimistic key", presentedKey, failed.id)
            assertEquals(OptimisticSendPhase.FAILED, controller.optimisticSendPhases[failed.id])
        }

    /** Eviction during the first send drops the row and membership without a failure notice. */
    @Test
    fun evictionDuringFirstSendRemovesTheBubbleAndEndsWithTheTerminalCallback() =
        runTest {
            val appState = appState()
            val events = mutableListOf<String>()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ -> throw IllegalStateException("GroupStateError::UseAfterEviction") },
                )

            controller.send(
                text = "evicted",
                onAccepted = { events += "accepted" },
                onTerminalFailure = { events += "terminal" },
                onDurablyAccepted = { events += "durable" },
            )

            assertEquals(listOf("accepted", "terminal"), events)
            assertTrue(controller.timeline.isEmpty())
            assertFalse(controller.isSelfMember)
            assertNull(appState.toast)
        }

    /** An ambiguous first send stays Pending and runs neither the terminal nor the durable callback. */
    @Test
    fun ambiguousFirstSendRunsNoTerminalOrDurableCallback() =
        runTest {
            val appState = appState()
            val events = mutableListOf<String>()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ -> throw MarmotKitException.Publish("send event timed out") },
                )

            controller.send(
                text = "uncertain",
                onAccepted = { events += "accepted" },
                onTerminalFailure = { events += "terminal" },
                onDurablyAccepted = { events += "durable" },
            )

            assertEquals(listOf("accepted"), events)
            val pending = controller.timeline.single()
            assertEquals(MessageStatus.Pending, pending.status)
            assertEquals(OptimisticSendPhase.ACCEPTANCE_UNKNOWN, controller.optimisticSendPhases[pending.id])
        }

    /** A manual retry keeps the row's key and republishes the text and reply target its first send resolved. */
    @Test
    fun manualRetryKeepsTheRowIdentityAndRepublishesTheCapturedReply() =
        runTest {
            val appState = appState()
            val published = mutableListOf<Pair<String?, String>>()
            lateinit var controller: ConversationController
            var retryRow: TimelineMessage? = null
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { replyTarget, _, _, text ->
                        published += replyTarget to text
                        if (published.size == 1) throw MarmotKitException.Publish("relay rejected event")
                        retryRow = controller.timeline.single()
                        successfulSendSummary()
                    },
                )
            controller.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            controller.send("reply once")
            val failed = controller.timeline.single()
            controller.replyingTo = timelineAppMessage("e5".repeat(32))

            controller.retryFailedSend(failed)

            assertEquals(listOf(REPLY_MESSAGE_ID to "reply once", REPLY_MESSAGE_ID to "reply once"), published)
            assertEquals(failed.id, retryRow?.id)
            assertEquals(failed.record.messageIdHex, retryRow?.record?.messageIdHex)
            assertEquals(MessageStatus.Pending, retryRow?.status)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertTrue(controller.optimisticSendPhases.isEmpty())
        }

    /** A retry whose send MDK already committed settles on that row without publishing again. */
    @Test
    fun retryOfACommittedProjectionCompletesDurableAcceptanceWithoutPublishing() =
        runTest {
            val appState = appState()
            var attempts = 0
            var durable = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        throw MarmotKitException.Publish("relay rejected event")
                    },
                )
            controller.send("hello", onDurablyAccepted = { durable += 1 })
            val failed = controller.timeline.single()
            assertNotNull(appState.toast)
            val committed = projectedMessage(failed.record.recordedAt, null, null, sourceMessageIdHex = null)
            applyProjection(controller, committed)

            controller.retryFailedSend(failed)

            assertEquals("a committed send is never published again", 1, attempts)
            assertEquals(1, durable)
            assertNull("durable acceptance retires the first attempt's notice", appState.toast)
            assertFalse(failed.id in controller.optimisticMessages)
            assertFalse(failed.id in controller.optimisticSendPhases)
        }

    /** Cancelling a retry while it waits to reconnect removes the row and publishes nothing more. */
    @Test
    fun cancellingARetryDuringBackoffRemovesTheRowWithoutPublishing() =
        runTest {
            val appState = appState()
            val retryAttemptFailed = CompletableDeferred<Unit>()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        attempts += 1
                        if (attempts == 1) throw MarmotKitException.Publish("relay rejected event")
                        retryAttemptFailed.complete(Unit)
                        throw MarmotKitException.Publish("connect relay failed")
                    },
                )
            controller.send("cancel my retry")
            val failed = controller.timeline.single()

            val retry = async { controller.retryFailedSend(failed) }
            retryAttemptFailed.await()
            yield()
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertTrue(controller.deleteMessage(controller.timeline.single().record, presentFailure = false))
            retry.await()

            assertEquals(2, attempts)
            assertTrue(controller.timeline.isEmpty())
            assertEquals(OptimisticSendPhase.CANCELLED, controller.optimisticSendPhases[failed.id])
            assertFalse(failed.id in controller.discardedDuringRetry)
        }
}
