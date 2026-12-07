package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.AutomaticStreamRetryCase
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.DroppedChatSubscriptions
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.FailFirstChatListSubscriptions
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.RestartingChatListSubscriptions
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.assertAutomaticStreamRetry
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.testChatsController
import dev.ipf.whitenoise.android.ui.chats.returnSmartFolderWindowsToTop
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/** End-to-end JVM coverage for recovery attribution through the chat-list projection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatListReconnectIntegrationTest {
    /** A recovered subscription row reaches the authoritative list under one generation. */
    @Test
    fun recoveryGenerationReachesTheAuthoritativeChatListRow() {
        val diagnostics = testRecoveryDiagnostics()
        val initialRow = notificationChatListRow().copy(lastMessage = null, unreadCount = 0uL, hasUnread = false)
        val subscription = ScriptedChatListSubscription(initialRow)
        val groupSubscription = ScriptedChatsSubscription()
        val appState = chatListTestAppState(diagnostics, subscription, groupSubscription)
        val controller =
            ChatsController(
                appState = appState,
                initialAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                memberSnapshotRetryDelay = { Long.MAX_VALUE },
                memberSnapshotLoader = { _, _ -> conversationTimelineMemberSnapshot().members },
            )
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscription.nextUpdateStarted.isCompleted }
            diagnostics.networkRestored(7L)
            diagnostics.attemptStarted(7L, 1)
            diagnostics.catchUpSucceeded(7L, 1)
            subscription.emit(
                ChatListSubscriptionUpdateFfi.Row(
                    row = notificationChatListRow(),
                    trigger = ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
                ),
            )

            awaitChatListCondition {
                controller.items
                    .singleOrNull()
                    ?.latest
                    ?.messageIdHex == ConversationTimelineTestIds.MESSAGE_B &&
                    controller.recoveryProjectionGeneration == 7L
            }
            val phases = diagnostics.samples().filter { it.generation == 7L }.map { it.phase }
            assertEquals(1uL, controller.items.single().unreadCount)
            assertTrue(
                phases.indexOf(PerformancePhase.CURRENT_REPLAY_COMPLETE) <
                    phases.indexOf(PerformancePhase.CHAT_LIST_SUBSCRIPTION_RECEIVED),
            )
            assertTrue(
                phases.indexOf(PerformancePhase.CHAT_LIST_SUBSCRIPTION_RECEIVED) <
                    phases.indexOf(PerformancePhase.CHAT_LIST_PROJECTION_PUBLISHED),
            )
        } finally {
            controller.onCleared()
            subscription.close()
            groupSubscription.close()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** An incomplete live replacement keeps a pinned DM visible until a reopened coherent frame arrives. */
    @Test
    fun missingPinnedChatKeepsLastFrameAndReopensTheWindows() {
        val pinned =
            notificationChatListRow().copy(
                groupIdHex = "aa".repeat(32),
                pinned = true,
                pinnedPosition = 0u,
                conversationKind = ChatConversationKindFfi.DIRECT,
            )
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32), pinned = false)
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val appState = chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions)
        val controller = testChatsController(appState)
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition {
                subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2
            }
            subscriptions.first.emitRows(listOf(group))

            awaitChatListCondition { subscriptions.first.closed }
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.items.map { it.id }.toSet())

            controller.retryLoad()
            awaitChatListCondition { subscriptions.second.nextUpdateStarted.isCompleted }
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.items.map { it.id }.toSet())
            assertEquals(2, subscriptions.activeOpenCount.get())
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Shallow scrolling must not disable recovery while the complete account list is still retained. */
    @Test
    fun hiddenAnchoredReplacementCannotDropAnActiveChatOnConversationReturn() {
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true, pinnedPosition = 0u)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32), pinned = false)
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            val anchor = ChatListAnchorOutcomeFfi.Retained(group.groupIdHex, 1u)
            subscriptions.first.emitRows(listOf(pinned, group), anchor)
            awaitChatListCondition {
                controller.chatListWindows?.installed(ChatListViewFfi.CHATS)?.anchor == anchor
            }
            controller.setChatListVisible(false)
            subscriptions.first.emitRows(listOf(group), ChatListAnchorOutcomeFfi.Retained(group.groupIdHex, 0u))
            awaitChatListCondition {
                subscriptions.first.closed || controller.chatRows.map { it.groupIdHex } == listOf(group.groupIdHex)
            }

            controller.setChatListVisible(true)
            assertEquals(
                "return must retain the known active chat while its window is recovered",
                setOf(pinned.groupIdHex, group.groupIdHex),
                controller.items.map { it.id }.toSet(),
            )
            assertTrue("the incomplete anchored window must retire", subscriptions.first.closed)
            controller.retryLoad()
            awaitChatListCondition { subscriptions.second.nextUpdateStarted.isCompleted }
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.items.map { it.id }.toSet())
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Closing a set inside a suspending keyed lookup must not publish its rejected rows. */
    @Test
    fun closedWindowDuringValidationKeepsTheLastCoherentFrame() {
        val pinned =
            notificationChatListRow().copy(
                groupIdHex = "aa".repeat(32),
                pinned = true,
                pinnedPosition = 0u,
                conversationKind = ChatConversationKindFfi.DIRECT,
            )
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32), pinned = false)
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            subscriptions.beforeKeyedLookup = { controller.chatListWindows?.close() }
            subscriptions.pinnedProjection = null
            subscriptions.first.emitRows(listOf(group))
            awaitChatListCondition { subscriptions.first.closed }
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.items.map { it.id }.toSet())
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** A second view's newer replacement must not be overwritten by a suspended first-view callback. */
    @Test
    fun crossViewReplacementDuringValidationKeepsTheNewestFrame() {
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val archived = notificationChatListRow().copy(groupIdHex = "cc".repeat(32), archived = true)
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        subscriptions.pinnedProjection = null
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var firstLookup = true
        subscriptions.suspendBeforeKeyedLookup = {
            if (firstLookup) {
                firstLookup = false
                entered.complete(Unit)
                release.await()
            }
        }
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            subscriptions.first.emitRows(listOf(group))
            awaitChatListCondition { entered.isCompleted }
            subscriptions.archived.emitRows(listOf(archived))
            awaitChatListCondition { controller.chatRows.any { it.groupIdHex == archived.groupIdHex } }
            release.complete(Unit)
            awaitChatListCondition { controller.chatRows.none { it.groupIdHex == pinned.groupIdHex } }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                setOf(group.groupIdHex, archived.groupIdHex),
                controller.chatRows.map { it.groupIdHex }.toSet(),
            )
        } finally {
            release.complete(Unit)
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** A window command during reconnect must not be overwritten by an older initial frame. */
    @Test
    fun commandDuringInitialValidationKeepsTheNewerFrame() {
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val subscriptions = DroppedChatSubscriptions(pinned, group, secondRows = listOf(pinned))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        subscriptions.suspendBeforeKeyedLookup = {
            entered.complete(Unit)
            release.await()
        }
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            subscriptions.groupProjection = null
            subscriptions.second.commandRows = listOf(pinned, group)
            subscriptions.first.close()
            awaitChatListCondition { entered.isCompleted }
            val command = bindScope.launch { controller.returnChatListToTop() }
            awaitChatListCondition {
                command.isCompleted &&
                    controller.chatRows.map { it.groupIdHex }.toSet() == setOf(pinned.groupIdHex, group.groupIdHex)
            }
            release.complete(Unit)
            awaitChatListCondition { subscriptions.second.nextUpdateStarted.isCompleted }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.chatRows.map { it.groupIdHex }.toSet())
        } finally {
            release.complete(Unit)
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Cancelling a suspended replacement callback retires its read without cancelling the controller's retry. */
    @Test
    fun closeDuringSuspendingValidationKeepsTheBindAliveForRetry() {
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        subscriptions.suspendBeforeKeyedLookup = {
            entered.complete(Unit)
            try {
                release.await()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val bind = bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            subscriptions.first.emitRows(listOf(group))
            awaitChatListCondition { entered.isCompleted }
            requireNotNull(controller.chatListWindows).close()
            awaitChatListCondition { cancelled.isCompleted && subscriptions.first.closed }
            assertTrue(bind.isActive)
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.items.map { it.id }.toSet())
            controller.retryLoad()
            awaitChatListCondition { subscriptions.second.nextUpdateStarted.isCompleted }
            assertTrue(bind.isActive)
            assertEquals(2, subscriptions.activeOpenCount.get())
            assertEquals(setOf(pinned.groupIdHex, group.groupIdHex), controller.items.map { it.id }.toSet())
        } finally {
            release.complete(Unit)
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** A captured old-account command can finish after teardown without changing the replacement list. */
    @Test
    fun retiredAccountCommandCannotOverwriteReplacementAccountRows() {
        val oldRow = notificationChatListRow().copy(groupIdHex = "aa".repeat(32))
        val replacementRow = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val freshRow = notificationChatListRow().copy(groupIdHex = "cc".repeat(32))
        val subscriptions = DroppedChatSubscriptions(oldRow, replacementRow, secondRows = listOf(replacementRow))
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        subscriptions.first.beforeCommand = {
            entered.complete(Unit)
            release.await()
        }
        subscriptions.first.commandRows = listOf(oldRow)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            val oldCommand = bindScope.launch { controller.reportVisibleChat(oldRow.groupIdHex) }
            awaitChatListCondition { entered.isCompleted }
            val teardown =
                bindScope.launch {
                    controller.closeLiveSubscriptionsForAccountTeardown(ConversationTimelineTestIds.ACCOUNT_REF)
                }
            awaitChatListCondition { teardown.isCompleted }
            assertFalse(subscriptions.first.closed)
            assertTrue(oldCommand.isActive)

            bindScope.launch { controller.bind("replacement-account") }
            awaitChatListCondition {
                subscriptions.second.nextUpdateStarted.isCompleted &&
                    controller.items.map { it.id } == listOf(replacementRow.groupIdHex)
            }
            release.complete(Unit)
            awaitChatListCondition { oldCommand.isCompleted && subscriptions.first.closed }
            assertFalse(oldCommand.isCancelled)
            assertEquals("replacement-account", controller.boundAccountRef)
            assertEquals(listOf(replacementRow.groupIdHex), controller.items.map { it.id })

            subscriptions.second.commandRows = listOf(replacementRow, freshRow)
            bindScope.launch { controller.returnChatListToTop() }
            awaitChatListCondition { controller.items.size == 2 }
            assertEquals(setOf(replacementRow.groupIdHex, freshRow.groupIdHex), controller.items.map { it.id }.toSet())
            subscriptions.second.emitRows(listOf(replacementRow))
            awaitChatListCondition { controller.items.map { it.id } == listOf(replacementRow.groupIdHex) }
        } finally {
            release.complete(Unit)
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun authoritativeArchiveLeaveAndDeleteCanRemoveTheChat() {
        val pinned =
            notificationChatListRow().copy(
                groupIdHex = "aa".repeat(32),
                pinned = true,
                pinnedPosition = 0u,
                conversationKind = ChatConversationKindFfi.DIRECT,
            )
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32), pinned = false)
        val removedRows =
            listOf(
                pinned.copy(archived = true),
                pinned.copy(selfMembership = dev.ipf.marmotkit.SelfMembershipFfi.LEFT),
                null,
            )
        removedRows.forEach { authoritative ->
            val subscriptions = DroppedChatSubscriptions(pinned, group)
            subscriptions.pinnedProjection = authoritative
            val appState = chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions)
            val controller = testChatsController(appState)
            val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
            try {
                awaitChatListCondition {
                    subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2
                }
                subscriptions.first.emitRows(listOf(group))

                awaitChatListCondition { controller.items.map { it.id } == listOf(group.groupIdHex) }
                assertEquals(1, subscriptions.activeOpenCount.get())
            } finally {
                controller.onCleared()
                subscriptions.closeAll()
                bindScope.cancel()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    /** A rejected stale replay cannot regress the row held by a mounted conversation. */
    @Test
    fun staleChatListReplayKeepsAttachedConversationOnTheAcceptedRow() {
        val fixture = attachedChatListFixture()
        fixture.appState.attachConversationController(fixture.conversation)
        try {
            fixture.chats.publishTestRow(fixture.directRow, ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH)
            assertTrue(fixture.conversation.isDm)
            val replay = advanceThroughNewerGroupRow(fixture)

            assertFalse(fixture.conversation.isDm)
            assertEquals(ChatConversationKindFfi.GROUP, fixture.conversation.latestChatListRow?.conversationKind)

            fixture.chats.publishTestRow(replay.staleRow, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)

            assertFalse(fixture.conversation.isDm)
            assertEquals(ChatConversationKindFfi.GROUP, fixture.conversation.latestChatListRow?.conversationKind)
            assertEquals(
                replay.acceptedMessageId,
                fixture.conversation.latestChatListRow
                    ?.lastMessage
                    ?.messageIdHex,
            )
        } finally {
            fixture.appState.detachConversationController(fixture.conversation)
            fixture.conversation.onCleared()
            fixture.chats.onCleared()
        }
    }

    /** Creates the attached controllers and their initial direct-conversation row. */
    private fun attachedChatListFixture(): AttachedChatListFixture {
        val liveSubscriptions =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = emptyList(),
                group = conversationTimelineTestGroup(),
            )
        val appState = conversationTimelineTestAppState(liveSubscriptions.subscriptions)
        val directRow =
            notificationChatListRow().copy(
                conversationKind = ChatConversationKindFfi.DIRECT,
                lastMessage =
                    notifiedMessagePreview().copy(
                        messageIdHex = "10".repeat(32),
                        plaintext = "initial",
                        timelineAt = 10uL,
                    ),
                activitySortAt = 10uL,
                updatedAt = 10uL,
            )
        val conversation =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                initialChatListRow = directRow,
            )
        val chats =
            ChatsController(
                appState = appState,
                initialAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        return AttachedChatListFixture(appState, conversation, chats, directRow)
    }

    /** Accepts a newer group row, then returns the older confirmed row for replay. */
    private fun advanceThroughNewerGroupRow(fixture: AttachedChatListFixture): StaleRowReplay {
        val optimisticId = "optimistic"
        val confirmedId = "ff".repeat(32)
        val incomingId = "0a".repeat(32)
        val optimistic =
            notifiedMessagePreview().copy(
                messageIdHex = optimisticId,
                plaintext = "sent",
                timelineAt = 20uL,
                deliveryState = ChatListMessageDeliveryStateFfi.PENDING,
            )
        assertTrue(fixture.chats.applyOptimisticSentPreview(fixture.directRow.groupIdHex, optimistic))
        fixture.chats.commitOptimisticSentPreview(fixture.directRow.groupIdHex, optimisticId, confirmedId)
        val confirmedDirectRow =
            fixture.directRow.copy(
                lastMessage =
                    optimistic.copy(
                        messageIdHex = confirmedId,
                        deliveryState = ChatListMessageDeliveryStateFfi.DELIVERED,
                    ),
                activitySortAt = 20uL,
                updatedAt = 20uL,
            )
        fixture.chats.publishTestRow(confirmedDirectRow, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        fixture.chats.publishTestRow(
            confirmedDirectRow.copy(
                conversationKind = ChatConversationKindFfi.GROUP,
                lastMessage =
                    optimistic.copy(
                        messageIdHex = incomingId,
                        plaintext = "incoming",
                        deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                    ),
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        return StaleRowReplay(confirmedDirectRow, incomingId)
    }

    /** Publishes one row through the production subscription reducer. */
    private fun ChatsController.publishTestRow(
        row: ChatListRowFfi,
        trigger: ChatListUpdateTriggerFfi,
    ) {
        applyChatListSubscriptionUpdate(
            accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
            update = ChatListSubscriptionUpdateFfi.Row(row = row, trigger = trigger),
        )
    }

    private data class AttachedChatListFixture(
        val appState: WhiteNoiseAppState,
        val conversation: ConversationController,
        val chats: ChatsController,
        val directRow: ChatListRowFfi,
    )

    private data class StaleRowReplay(
        val staleRow: ChatListRowFfi,
        val acceptedMessageId: String,
    )

    /** Either paired stream can end; each recovery remains current and never repeats full catch-up. */
    @Test
    fun repeatedStreamTerminationPerformsOnlyOneFullCatchUp() {
        val marmotCalls = AtomicInteger()
        val subscriptions = RestartingChatListSubscriptions()
        val appState =
            chatListTestAppState(
                diagnostics = testRecoveryDiagnostics(),
                liveSubscriptions = subscriptions.liveSubscriptions,
                marmotAccessObserver = { marmotCalls.incrementAndGet() },
            )
        val controller = testChatsController(appState)
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition {
                subscriptions.hasStarted(0) && marmotCalls.get() == EXPECTED_BIND_MARMOT_CALLS
            }
            val initialAttempt = controller.connectionState.sessionAttemptId
            subscriptions.terminate(0)
            controller.retryLoad()

            awaitChatListCondition { subscriptions.hasStarted(1) }
            assertTrue(controller.connectionState.sessionAttemptId > initialAttempt)
            val secondAttempt = controller.connectionState.sessionAttemptId
            subscriptions.terminateChats(1)
            controller.retryLoad()

            awaitChatListCondition { subscriptions.hasStarted(2) }
            assertTrue(controller.connectionState.sessionAttemptId > secondAttempt)
            assertEquals(ConversationTimelineTestIds.ACCOUNT_REF, controller.connectionState.accountRef)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

            assertEquals(
                "stream reopening must not repeat full catch-up",
                EXPECTED_BIND_MARMOT_CALLS,
                marmotCalls.get(),
            )
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Both ordinary EOF sources and their simultaneous end use one automatic bounded retry. */
    @Test
    fun automaticStreamCompletionRetriesOnceWithoutAnotherCatchUp() {
        AutomaticStreamRetryCase.entries.forEach { assertAutomaticStreamRetry(it, failed = false) }
    }

    /** Unexpected failure of either source follows the same current-owner retry without manual Retry. */
    @Test
    fun automaticStreamFailureRetriesOnceWithoutAnotherCatchUp() {
        AutomaticStreamRetryCase.entries.forEach { assertAutomaticStreamRetry(it, failed = true) }
    }

    /** An early open failure retains the already-started catch-up for the successful reopen. */
    @Test
    fun earlyOpenFailureRetainsPendingCatchUpUntilReopen() {
        val marmotCalls = AtomicInteger()
        val subscriptions = FailFirstChatListSubscriptions()
        val appState =
            chatListTestAppState(
                diagnostics = testRecoveryDiagnostics(),
                liveSubscriptions = subscriptions.liveSubscriptions,
                marmotAccessObserver = { marmotCalls.incrementAndGet() },
            )
        val controller =
            ChatsController(
                appState = appState,
                initialAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                initialLocalSnapshot = emptyLocalSnapshot(),
                memberSnapshotRetryDelay = { Long.MAX_VALUE },
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition {
                subscriptions.openAttempts.get() == 1 && marmotCalls.get() == EXPECTED_BIND_MARMOT_CALLS
            }
            controller.retryLoad()

            awaitChatListCondition {
                subscriptions.hasStableStreamStarted() &&
                    controller.connectionState.phase == ChatListConnectionPhase.Idle
            }

            assertEquals(
                "the reopen must observe the original catch-up",
                EXPECTED_BIND_MARMOT_CALLS,
                marmotCalls.get(),
            )
            assertEquals(2, subscriptions.openAttempts.get())
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Supplies a rendered empty target projection before live streams open. */
    private fun emptyLocalSnapshot(): AccountSwitchLocalSnapshot =
        AccountSwitchLocalSnapshot(
            accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
            activeAccountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
            rows = emptyList(),
            groups = emptyList(),
            memberIds = emptyList(),
            profiles = emptyList(),
        )

    private companion object {
        // Binding performs one draft-summary read plus the one full catch-up under test.
        const val EXPECTED_BIND_MARMOT_CALLS = 2
    }
}

/** Exercises the native window adapter used on advanced-folder entry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class SmartFolderWindowResetTest {
    /** Advanced-folder entry restores the newest active and archived rows after a shifted window. */
    @Test
    fun smartFolderEntryRestoresBothLoadedWindows() {
        val older = notificationChatListRow().copy(groupIdHex = "aa".repeat(32))
        val newest = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val archived = newest.copy(groupIdHex = "cc".repeat(32), archived = true)
        val subscriptions = DroppedChatSubscriptions(older, newest)
        val controller =
            testChatsController(
                chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions),
            )
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            subscriptions.groupProjection = null
            subscriptions.first.emitRows(listOf(older))
            awaitChatListCondition { controller.items.map { it.id } == listOf(older.groupIdHex) }
            subscriptions.pinnedProjection = null
            subscriptions.groupProjection = newest
            subscriptions.first.commandRows = listOf(newest)
            subscriptions.archived.commandRows = listOf(archived)
            val command = bindScope.launch { controller.returnSmartFolderWindowsToTop() }
            awaitChatListCondition {
                command.isCompleted &&
                    controller.items.map { it.id } == listOf(newest.groupIdHex) &&
                    controller.archivedItems.map { it.id } == listOf(archived.groupIdHex)
            }
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
