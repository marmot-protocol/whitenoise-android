package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ConversationVisibleReadIntegrationTest : ConversationVisibleReadTestSupport() {
    @Test
    fun firstVisibleReadClearsManualAttentionAtSavedWatermarkBeforeReturningToList() {
        val reminder = reminderRow()
        val read = reminder.copy(manuallyMarkedUnread = false, hasUnread = false)
        withBootstrapped(reminder, onRead = { read }) { fixture, chats ->
            chats.setChatListVisible(false)
            val controller = controller(fixture.appState, reminder)
            assertEquals(MESSAGE_ID, controller.lastReadMessageId)
            controller.markReadUpTo(MESSAGE_ID)
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(1, fixture.markReadCalls.get())
            assertEquals(
                listOf(Triple(ConversationTimelineTestIds.ACCOUNT_REF, reminder.groupIdHex, MESSAGE_ID)),
                fixture.markReadRequests,
            )
            chats.setChatListVisible(true)
            val returned = chats.items.single().projection!!
            assertFalse(returned.manuallyMarkedUnread)
            assertFalse(returned.hasUnread)
            assertEquals(0uL, returned.unreadCount)
            assertEquals(reminder.lastReadMessageIdHex, returned.lastReadMessageIdHex)
            assertEquals(reminder.lastReadTimelineAt, returned.lastReadTimelineAt)
            chats.applyChatListRow(reminder)
            controller.markReadUpTo(MESSAGE_ID)
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(2, fixture.markReadCalls.get())
            controller(fixture.appState, reminder).markReadUpTo(MESSAGE_ID)
            assertEquals(3, fixture.markReadCalls.get())
        }
    }

    @Test
    fun olderSameMessageReadFailureCannotUndoNewerSuccessfulRead() {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val reminder = reminderRow()
        withBootstrapped(
            reminder,
            onRead = {
                if (calls.incrementAndGet() == 1) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    error("older read rejected")
                }
                reminder.copy(manuallyMarkedUnread = false, hasUnread = false)
            },
            cleanup = { release.countDown() },
        ) { fixture, chats ->
            val controller = controller(fixture.appState, reminder)
            val older = async { controller.markReadUpTo(MESSAGE_ID) }
            started.await()
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(2, fixture.markReadCalls.get())
            assertFalse("older request must still be in flight", older.isCompleted)
            assertFalse(chats.chatItemForGroup(reminder.groupIdHex)!!.projection!!.manuallyMarkedUnread)
            release.countDown()
            older.await()
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(2, fixture.markReadCalls.get())
            assertEquals(MESSAGE_ID, controller.lastReadMessageId)
        }
    }

    @Test
    fun overlappingReadFailuresCannotSuppressRetryOfEarlierMessage() {
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val calls = AtomicInteger()
        val newerId = "cc".repeat(32)
        val row = overlappingUnreadRow(newerId)
        withBootstrapped(
            row,
            onRead = {
                when (calls.incrementAndGet()) {
                    1 -> {
                        firstStarted.complete(Unit)
                        check(releaseFirst.await(15, TimeUnit.SECONDS))
                        error("earlier read rejected")
                    }
                    2 -> {
                        secondStarted.complete(Unit)
                        check(releaseSecond.await(15, TimeUnit.SECONDS))
                        error("later read rejected")
                    }
                    else ->
                        row.copy(
                            lastReadMessageIdHex = MESSAGE_ID,
                            lastReadTimelineAt = 2uL,
                            unreadCount = 1uL,
                            firstUnreadMessageIdHex = newerId,
                        )
                }
            },
            cleanup = {
                releaseFirst.countDown()
                releaseSecond.countDown()
            },
        ) { fixture, _ ->
            val controller = controller(fixture.appState, row)
            val first = async { controller.markReadUpTo(MESSAGE_ID) }
            firstStarted.await()
            val second = async { controller.markReadUpTo(newerId) }
            secondStarted.await()
            assertEquals(2, fixture.markReadCalls.get())
            releaseFirst.countDown()
            first.await()
            assertFalse(second.isCompleted)
            releaseSecond.countDown()
            second.await()
            assertEquals(ConversationTimelineTestIds.MESSAGE_A, controller.lastReadMessageId)
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(3, fixture.markReadCalls.get())
            assertEquals(listOf(MESSAGE_ID, newerId, MESSAGE_ID), fixture.markReadRequests.map { it.third })
        }
    }

    @Test
    fun readingSavedWatermarkPreservesNewerUnreadMessages() {
        val newerId = "cc".repeat(32)
        val reminder =
            reminderRow().let { row ->
                row.copy(
                    lastMessage = row.lastMessage!!.copy(messageIdHex = newerId, timelineAt = 3uL),
                    unreadCount = 1uL,
                    firstUnreadMessageIdHex = newerId,
                )
            }
        withBootstrapped(reminder, onRead = { reminder.copy(manuallyMarkedUnread = false) }) { fixture, chats ->
            val returned =
                roundTripList(chats) { controller(fixture.appState, reminder).markReadUpTo(MESSAGE_ID) }
            assertEquals(1, fixture.markReadCalls.get())
            assertFalse(returned.manuallyMarkedUnread)
            assertTrue(returned.hasUnread)
            assertEquals(1uL, returned.unreadCount)
            assertEquals(newerId, returned.firstUnreadMessageIdHex)
            assertEquals(MESSAGE_ID, returned.lastReadMessageIdHex)
        }
    }

    @Test
    fun mutedChatVisibleReadStillClearsTheChatListRow() {
        val reminder = reminderRow().copy(muted = true)
        val read = reminder.copy(manuallyMarkedUnread = false, hasUnread = false)
        withBootstrapped(reminder, onRead = { read }) { fixture, chats ->
            val returned =
                roundTripList(chats) { controller(fixture.appState, reminder).markReadUpTo(MESSAGE_ID) }
            assertEquals(1, fixture.markReadCalls.get())
            assertFalse(returned.manuallyMarkedUnread)
            assertFalse(returned.hasUnread)
        }
    }

    @Test
    fun failedFirstVisibleReadCanRetryTheSavedWatermark() {
        var attempts = 0
        val reminder = reminderRow()
        withBootstrapped(
            reminder,
            onRead = {
                attempts += 1
                if (attempts == 1) error("read rejected")
                reminder.copy(manuallyMarkedUnread = false, hasUnread = false)
            },
        ) { fixture, _ ->
            val controller = controller(fixture.appState, reminder)
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(MESSAGE_ID, controller.lastReadMessageId)
            controller.markReadUpTo(MESSAGE_ID)
            controller.markReadUpTo(MESSAGE_ID)
            assertEquals(2, fixture.markReadCalls.get())
        }
    }

    @Test
    fun missingVisibleMessageDoesNotFabricateAReadRequest() {
        val reminder = reminderRow().copy(lastMessage = null, lastReadMessageIdHex = null, lastReadTimelineAt = null)
        withBootstrapped(reminder, onRead = { error("must not mark invisible content read") }) { fixture, _ ->
            val controller = controller(fixture.appState, reminder)
            controller.markReadUpTo("")
            controller.markReadUpTo("optimistic-message")
            assertEquals(0, fixture.markReadCalls.get())
            assertEquals(null, controller.lastReadMessageId)
        }
    }

    @Test
    fun explicitMarkReadClearsEmptyChatManualReminderWithoutInventingMessageId() {
        val reminder = reminderRow().copy(lastMessage = null, lastReadMessageIdHex = null, lastReadTimelineAt = null)
        val read = reminder.copy(manuallyMarkedUnread = false, hasUnread = false)
        withBootstrapped(
            reminder,
            onManualUnread = { read },
            onRead = { error("no message read is available") },
        ) { fixture, chats ->
            val returned = roundTripList(chats) { assertTrue(chats.markAllRead(chats.items.single())) }
            assertFalse(returned.manuallyMarkedUnread)
            assertFalse(returned.hasUnread)
            assertEquals(null, returned.lastReadMessageIdHex)
            assertEquals(null, returned.lastReadTimelineAt)
            assertEquals(0, fixture.markReadCalls.get())
            assertEquals(
                listOf(Triple(ConversationTimelineTestIds.ACCOUNT_REF, reminder.groupIdHex, false)),
                fixture.manualUnreadWrites,
            )
        }
    }

    @Test
    fun clearingReminderWithoutKnownTailPreservesNativeUnreadCountAndWatermark() {
        val reminder = reminderRow().copy(lastMessage = null, unreadCount = 1uL)
        val read = reminder.copy(manuallyMarkedUnread = false)
        withBootstrapped(
            reminder,
            onManualUnread = { read },
            onRead = { error("no known message to read") },
        ) { fixture, chats ->
            val returned = roundTripList(chats) { assertTrue(chats.markAllRead(chats.items.single())) }
            assertFalse(returned.manuallyMarkedUnread)
            assertTrue(returned.hasUnread)
            assertEquals(1uL, returned.unreadCount)
            assertEquals(MESSAGE_ID, returned.lastReadMessageIdHex)
            assertEquals(reminder.lastReadTimelineAt, returned.lastReadTimelineAt)
            assertEquals(0, fixture.markReadCalls.get())
            assertEquals(1, fixture.manualUnreadWrites.size)
        }
    }

    @Test
    fun explicitMarkReadWithoutTailOrManualReminderRemainsANoOp() {
        val row = reminderRow().copy(lastMessage = null, manuallyMarkedUnread = false, hasUnread = false)
        withBootstrapped(
            row,
            onManualUnread = { error("no reminder to clear") },
            onRead = { error("no message to read") },
        ) { fixture, chats ->
            assertFalse(chats.markAllRead(chats.items.single()))
            assertTrue(fixture.manualUnreadWrites.isEmpty())
            assertEquals(0, fixture.markReadCalls.get())
        }
    }

    private fun withBootstrapped(
        row: ChatListRowFfi,
        onManualUnread: ((Boolean) -> ChatListRowFfi?)? = null,
        onRead: () -> ChatListRowFfi?,
        cleanup: () -> Unit = {},
        block: suspend CoroutineScope.(NotificationBootstrapTestFixture, ChatsController) -> Unit,
    ) = runBlocking {
        val fixture = fixture(row, onManualUnread = onManualUnread, onRead = onRead)
        try {
            fixture.bootstrap()
            block(fixture, attachChats(fixture.appState, row))
        } finally {
            cleanup()
            closeFixture(fixture)
        }
    }

    private suspend fun roundTripList(
        chats: ChatsController,
        action: suspend () -> Unit,
    ): ChatListRowFfi {
        chats.setChatListVisible(false)
        action()
        chats.setChatListVisible(true)
        return chats.items.single().projection!!
    }
}
