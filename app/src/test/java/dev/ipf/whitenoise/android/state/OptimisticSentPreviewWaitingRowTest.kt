package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.DELIVERED
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.FAILED
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.NOT_APPLICABLE
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.PENDING
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardScope
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.applySubscriptionChatListRow
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.controllerWithRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.preview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.replaceRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.row
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.withLast
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * While a message waits to be sent, MarmotKit's row already carries it as pending. The list keeps its own preview and
 * holds that row's message back, but everything else on the row is settled and must show at once: marking the chat
 * unread, reading it, muting it or renaming it cannot wait for the network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class OptimisticSentPreviewWaitingRowTest {
    @Test
    fun markUnreadShowsWhileTheMessageWaits() {
        val controller = controllerWithAWaitingSend()

        controller.applyChatListActionRow(waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true))

        assertTrue(controller.projection().manuallyMarkedUnread)
        assertTrue(controller.projection().hasUnread)
        assertEquals("temp", controller.projection().lastMessage?.messageIdHex)
    }

    @Test
    fun markUnreadFromTheSubscriptionOrASnapshotShowsWhileTheMessageWaits() {
        val unread = waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true)
        val subscribed = controllerWithAWaitingSend()
        applySubscriptionChatListRow(subscribed, unread, ChatListUpdateTriggerFfi.MANUAL_UNREAD_CHANGED)
        assertTrue(subscribed.projection().manuallyMarkedUnread)

        val refreshed = controllerWithAWaitingSend()
        refreshed.setChatListVisible(false)
        replaceRows(refreshed, listOf(unread))
        refreshed.setChatListVisible(true)
        assertTrue(refreshed.projection().manuallyMarkedUnread)
    }

    @Test
    fun clearingUnreadShowsWhileTheMessageWaits() {
        val controller = controllerWithAWaitingSend(before = { copy(manuallyMarkedUnread = true, hasUnread = true) })

        controller.applyChatListActionRow(waitingRow())

        assertFalse(controller.projection().manuallyMarkedUnread)
        assertFalse(controller.projection().hasUnread)
    }

    @Test
    fun aFailedSendKeepsTheUnreadMarkAndADiscardRestoresTheEarlierMessage() {
        val controller = controllerWithAWaitingSend()
        controller.applyChatListActionRow(waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true))

        controller.failOptimisticSentPreview(CHAT, "temp")
        assertEquals(FAILED, controller.projection().lastMessage?.deliveryState)
        assertTrue(controller.projection().manuallyMarkedUnread)

        controller.rollbackOptimisticSentPreview(CHAT, "temp")
        assertEquals("message-$CHAT", controller.projection().lastMessage?.messageIdHex)
        assertEquals(10uL, controller.projection().activitySortAt)
        assertTrue(controller.projection().manuallyMarkedUnread)
    }

    @Test
    fun aConfirmedSendKeepsTheUnreadMark() {
        val controller = controllerWithAWaitingSend()
        controller.applyChatListActionRow(waitingRow().copy(manuallyMarkedUnread = true, hasUnread = true))

        controller.commitOptimisticSentPreview(CHAT, "temp", "native")

        assertEquals("native", controller.projection().lastMessage?.messageIdHex)
        assertTrue(controller.projection().manuallyMarkedUnread)
    }

    /** With two waiting sends, confirming the first keeps a newer unread mark even if the second later fails. */
    @Test
    fun confirmingAnOlderWaitingMessageKeepsANewerUnreadMark() {
        val controller = controllerWithAWaitingSend()
        controller.applyChatListActionRow(waitingRow())
        controller.applyOptimisticSentPreview(CHAT, preview("temp-2", "second", 30uL))
        val secondWaiting =
            row(CHAT, "Beta", 30uL)
                .withLast("native-2", "second", PENDING)
                .copy(manuallyMarkedUnread = true, hasUnread = true)
        controller.applyChatListActionRow(secondWaiting)

        controller.commitOptimisticSentPreview(CHAT, "temp", "native")
        assertTrue(controller.projection().manuallyMarkedUnread)
        assertTrue(controller.projection().hasUnread)

        controller.failOptimisticSentPreview(CHAT, "temp-2")
        assertTrue(controller.projection().manuallyMarkedUnread)
        controller.rollbackOptimisticSentPreview(CHAT, "temp-2")
        assertTrue(controller.projection().manuallyMarkedUnread)
    }

    /** Mark as read targets the native chat tail rather than the temporary waiting-send UUID, or clears the flag. */
    @Test
    fun markAllReadTargetsTheNativeMessageWhileASendWaits() =
        runBlocking {
            val readTargets = mutableListOf<String>()
            val manualClears = mutableListOf<Boolean>()
            val cleared = waitingRow()
            val withNativeTail =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL).copy(manuallyMarkedUnread = true, hasUnread = true),
                    onMarkRead = {
                        readTargets += it
                        cleared
                    },
                    onSetManualUnread = {
                        manualClears += it
                        cleared
                    },
                )
            withNativeTail.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))

            assertTrue(withNativeTail.markAllRead(withNativeTail.items.single()))
            assertEquals(listOf("message-$CHAT"), readTargets)
            assertEquals(emptyList<Boolean>(), manualClears)
            assertFalse(withNativeTail.projection().manuallyMarkedUnread)
            assertEquals("temp", withNativeTail.projection().lastMessage?.messageIdHex)

            readTargets.clear()
            manualClears.clear()
            val withoutNativeTail =
                controllerWithFakeMarmot(
                    initialRow =
                        row(CHAT, "Beta", 10uL).copy(
                            lastMessage = null,
                            manuallyMarkedUnread = true,
                            hasUnread = true,
                        ),
                    onMarkRead = {
                        readTargets += it
                        cleared
                    },
                    onSetManualUnread = {
                        manualClears += it
                        cleared
                    },
                )
            withoutNativeTail.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))

            assertTrue(withoutNativeTail.markAllRead(withoutNativeTail.items.single()))
            assertEquals(emptyList<String>(), readTargets)
            assertEquals(listOf(false), manualClears)
            assertFalse(withoutNativeTail.projection().manuallyMarkedUnread)
            assertEquals("temp", withoutNativeTail.projection().lastMessage?.messageIdHex)
        }

    @Test
    fun markAllReadPagesPastUnpublishedSendsWithoutReadingFutureIncomingMessages() =
        runBlocking {
            val pending = localSend("pending")
            val failed = localSend("failed").copy(invalidationStatus = "local_publish_failed")
            val peerConfirmed = localSend("peer-confirmed").copy(recipientConfirmed = true)
            val newestReceived = received("previously-unread", 10uL)
            val queryCursors = mutableListOf<String?>()
            val readTargets = mutableListOf<String>()
            val folded = waitingRow().copy(hasUnread = true, unreadCount = 1uL)
            val controller =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL).copy(lastMessage = null),
                    onMarkRead = {
                        readTargets += it
                        waitingRow()
                    },
                    onSetManualUnread = { error("The chat has an accepted message") },
                    readTimeline = { _, query ->
                        queryCursors += query.beforeMessageId
                        when (query.beforeMessageId) {
                            null -> TimelinePageFfi(listOf(pending, failed, peerConfirmed), true, false)
                            pending.messageIdHex -> {
                                assertEquals(pending.timelineAt, query.before)
                                wholeHistory(newestReceived)
                            }
                            else -> error("Unexpected cursor ${query.beforeMessageId}")
                        }
                    },
                )
            controller.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
            controller.setChatListVisible(false)
            replaceRows(controller, listOf(folded))
            controller.setChatListVisible(true)

            assertTrue(controller.markAllRead(controller.items.single()))
            assertEquals(listOf(null, pending.messageIdHex), queryCursors)
            assertEquals(listOf(newestReceived.messageIdHex), readTargets)
            assertFalse(controller.projection().hasUnread)

            controller.failOptimisticSentPreview(CHAT, "temp")
            controller.rollbackOptimisticSentPreview(CHAT, "temp")
            val future = received("future", 11uL)
            // MDK sorts rows with no source id or epoch after every accepted row.
            val unread =
                readTargets.single() == newestReceived.messageIdHex &&
                    future.sourceEpoch!! > newestReceived.sourceEpoch!!
            val update =
                row(CHAT, "Beta", 30uL)
                    .withLast(future.messageIdHex, "arrived after Mark as read", NOT_APPLICABLE)
                    .copy(hasUnread = unread, unreadCount = if (unread) 1uL else 0uL)
            applySubscriptionChatListRow(controller, update, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
            assertTrue(controller.projection().hasUnread)
            assertEquals(1uL, controller.projection().unreadCount)
        }

    @Test
    fun markAllReadClearsOnlyManualUnreadWhenAStoredSendIsStillUnpublished() =
        runBlocking {
            val manualClears = mutableListOf<Boolean>()
            val failed =
                waitingRow()
                    .withLast("failed", "hello", FAILED)
                    .copy(manuallyMarkedUnread = true, hasUnread = true)
            val controller =
                controllerWithFakeMarmot(
                    initialRow = failed,
                    onMarkRead = { error("Unpublished ID $it must never become the read watermark") },
                    onSetManualUnread = {
                        manualClears += it
                        failed.copy(manuallyMarkedUnread = false, hasUnread = false)
                    },
                    readTimeline = { _, _ ->
                        wholeHistory(localSend("failed").copy(invalidationStatus = "local_publish_failed"))
                    },
                )

            assertTrue(controller.markAllRead(controller.items.single()))
            assertEquals(listOf(false), manualClears)
            assertFalse(controller.projection().manuallyMarkedUnread)
            assertFalse(controller.projection().hasUnread)
        }

    /** Keeps notifications when clearing the manual marker leaves authoritative incoming unread messages. */
    @Test
    fun aManualOnlyClearKeepsNotificationsForUnreadMessages() =
        runBlocking {
            val unread =
                waitingRow()
                    .copy(manuallyMarkedUnread = true, hasUnread = true, unreadCount = 2uL)
            val controller =
                controllerWithFakeMarmot(
                    initialRow = unread,
                    onMarkRead = { error("The timeline returned no accepted messages") },
                    onSetManualUnread = { manual -> unread.copy(manuallyMarkedUnread = manual) },
                    readTimeline = { _, _ -> wholeHistory() },
                )
            val cardScope = ConversationCardScope(OptimisticSentPreviewFixtures.ACCOUNT_REF, CHAT)

            ConversationCardPostSynchronizer.withRegisteredShow("manual-clear-card", 1, cardScope) { card ->
                assertTrue(controller.markAllRead(controller.items.single()))
                assertTrue(ConversationCardPostSynchronizer.isShowNotDismissed(card))
            }
            assertFalse(controller.projection().manuallyMarkedUnread)
            assertEquals(2uL, controller.projection().unreadCount)
            controller.onCleared()
        }

    /** A failed timeline lookup preserves incoming unread activity and the manual marker. */
    @Test
    fun failedReadLookupKeepsUnreadAndManualReminderWithOrWithoutAnOlderIncomingId() =
        runBlocking {
            for (knownIncoming in listOf(false, true)) {
                val unread =
                    waitingRow()
                        .withLast("outgoing", "hello", DELIVERED)
                        .copy(hasUnread = true, unreadCount = 2uL, manuallyMarkedUnread = true)
                val previous =
                    row(CHAT, "Beta", 10uL).copy(
                        hasUnread = true,
                        unreadCount = 2uL,
                        manuallyMarkedUnread = true,
                    )
                val controller =
                    controllerWithFakeMarmot(
                        initialRow = if (knownIncoming) previous else unread,
                        onMarkRead = { error("A partial read must not use the older ID") },
                        onSetManualUnread = { error("A failed read must keep the reminder") },
                        readTimeline = { _, _ -> error("Native timeline unavailable") },
                    )
                if (knownIncoming) {
                    controller.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
                    controller.commitOptimisticSentPreview(CHAT, "temp", "outgoing")
                }
                val cardScope = ConversationCardScope(OptimisticSentPreviewFixtures.ACCOUNT_REF, CHAT)
                ConversationCardPostSynchronizer.withRegisteredShow("unread-card", 1, cardScope) { card ->
                    assertFalse(controller.markAllRead(controller.items.single()))
                    assertTrue(ConversationCardPostSynchronizer.isShowNotDismissed(card))
                }
                assertTrue(controller.projection().hasUnread)
                assertEquals(2uL, controller.projection().unreadCount)
                assertTrue(controller.projection().manuallyMarkedUnread)
                controller.onCleared()
            }
        }

    @Test
    fun markAllReadChecksCanonicalOrderingEvenWhenANativePreviewShowsDelivered() =
        runBlocking {
            val targets = mutableListOf<String>()
            val controller =
                controllerWithFakeMarmot(
                    initialRow = waitingRow().withLast("peer-confirmed", "hello", DELIVERED),
                    onMarkRead = {
                        targets += it
                        waitingRow()
                    },
                    onSetManualUnread = { error("There is an accepted message") },
                    readTimeline = { _, _ ->
                        val receipt = localSend("peer-confirmed").copy(recipientConfirmed = true)
                        wholeHistory(received("canonical", 10uL), receipt)
                    },
                )

            assertTrue(controller.markAllRead(controller.items.single()))
            assertEquals(listOf("canonical"), targets)
        }

    @Test
    fun markAllReadTargetsTheConfirmedSendBeforeItsListEcho() =
        runBlocking {
            val targets = mutableListOf<String>()
            val controller =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL),
                    onMarkRead = {
                        targets += it
                        waitingRow()
                    },
                    onSetManualUnread = { error("The send has a native ID") },
                    readTimeline = { _, _ ->
                        wholeHistory(localSend("confirmed").copy(sourceMessageIdHex = "source", sourceEpoch = 10uL))
                    },
                )
            controller.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
            controller.commitOptimisticSentPreview(CHAT, "temp", "confirmed")

            assertTrue(controller.markAllRead(controller.items.single()))
            assertEquals(listOf("confirmed"), targets)
        }

    @Test
    fun markAllReadUsesTheNewerSameSecondIncomingTail() =
        runBlocking {
            val targets = mutableListOf<String>()
            val incoming = row(CHAT, "Beta", 20uL).withLast("aa-incoming", "incoming", NOT_APPLICABLE)
            val controller =
                controllerWithFakeMarmot(
                    initialRow = row(CHAT, "Beta", 10uL),
                    onMarkRead = {
                        targets += it
                        incoming
                    },
                    onSetManualUnread = { error("The incoming message has a native ID") },
                )
            controller.applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
            controller.applyChatListActionRow(waitingRow().withLast("zz-waiting", "hello", PENDING))
            applySubscriptionChatListRow(controller, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)

            assertTrue(controller.markAllRead(controller.items.single()))
            assertEquals(listOf("aa-incoming"), targets)
        }

    /** Builds a controller backed by a fake native runtime that records read-action calls. */
    private fun controllerWithFakeMarmot(
        initialRow: ChatListRowFfi,
        onMarkRead: (String) -> ChatListRowFfi,
        onSetManualUnread: (Boolean) -> ChatListRowFfi,
        readTimeline: TimelineReads = { _, query -> error("Unexpected timeline read: $query") },
    ): ChatsController {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "markTimelineMessageRead" -> onMarkRead(args!![2] as String)
                    "setChatManuallyUnread" -> onSetManualUnread(args!![2] as Boolean)
                    "timelineMessages" -> readTimeline(args!![0] as String, args[1] as TimelineMessageQueryFfi)
                    "toString" -> "OptimisticSentPreviewWaitingRowFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        val app =
            WhiteNoiseAppState(
                context = RuntimeEnvironment.getApplication(),
                draftStore = DraftStore(StateBMemoryDrafts()),
                accountIdHexResolver = { null },
                accounts =
                    listOf(
                        stateBAccount(
                            OptimisticSentPreviewFixtures.ACCOUNT_REF,
                            OptimisticSentPreviewFixtures.ACCOUNT_ID,
                        ),
                    ),
                activeAccountRef = OptimisticSentPreviewFixtures.ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
            )
        return controllerWithRows(app, initialRow).apply {
            boundAccountRef = OptimisticSentPreviewFixtures.ACCOUNT_REF
        }
    }

    private fun localSend(id: String): TimelineMessageRecordFfi =
        stateBTimelineRecord().copy(
            groupIdHex = CHAT,
            messageIdHex = id,
            direction = "sent",
            timelineAt = 20uL,
        )

    private fun received(
        id: String,
        epoch: ULong,
    ): TimelineMessageRecordFfi =
        stateBTimelineRecord().copy(
            groupIdHex = CHAT,
            messageIdHex = id,
            sourceMessageIdHex = "source-$id",
            sourceEpoch = epoch,
            timelineAt = epoch,
        )

    /** A visible one-chat list whose newest message is still waiting to be sent. */
    private fun controllerWithAWaitingSend(before: ChatListRowFfi.() -> ChatListRowFfi = { this }): ChatsController =
        controllerWithRows(row(CHAT, "Beta", 10uL).before()).apply {
            applyOptimisticSentPreview(CHAT, preview("temp", "hello", 20uL))
        }

    /** MarmotKit's row for the same chat: it already holds the waiting message, under its own id. */
    private fun waitingRow(): ChatListRowFfi = row(CHAT, "Beta", 20uL).withLast("native", "hello", PENDING)

    /** The row the list shows, whatever the visible frame has recomposed. */
    private fun ChatsController.projection(): ChatListRowFfi {
        val rows = OptimisticSentPreviewFixtures.backingRows(this)
        return rows.getValue(CHAT)
    }

    private companion object {
        const val CHAT = "chat-b"
    }
}
