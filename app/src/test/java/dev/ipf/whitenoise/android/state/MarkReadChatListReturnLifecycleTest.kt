package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regression for #1415: the first open/read/return clears row badges and the account aggregate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MarkReadChatListReturnLifecycleTest {
    @Test
    fun firstOpenReadReturn_rejectsStaleSubscriptionAndClearsBadges() {
        val appState = testAppState()
        val controller = ChatsController(appState)
        bindAccount(controller)
        controller.setChatListVisible(false)
        controller.applyChatListRow(unreadRow(unreadCount = 3uL))
        controller.setChatListVisible(true)
        assertEquals(
            3uL,
            controller.items
                .single()
                .projection
                ?.unreadCount,
        )
        assertEquals(3uL, appState.unreadCountForAccount(ACCOUNT_REF))
        controller.setChatListVisible(false)
        controller.applyChatListRow(readThroughTailRow())
        applySubscriptionRow(
            controller,
            unreadRow(unreadCount = 3uL).copy(lastReadTimelineAt = TAIL_AT, lastReadMessageIdHex = TAIL_ID),
            ChatListUpdateTriggerFfi.UNREAD_CHANGED,
        )
        controller.setChatListVisible(true)
        assertEquals(
            0uL,
            controller.items
                .single()
                .projection
                ?.unreadCount,
        )
        assertEquals(0uL, appState.unreadCountForAccount(ACCOUNT_REF))
    }

    private fun bindAccount(controller: ChatsController) {
        ChatsController::class.java
            .getDeclaredField("accountRef")
            .apply { isAccessible = true }
            .set(controller, ACCOUNT_REF)
    }

    private fun applySubscriptionRow(
        controller: ChatsController,
        row: ChatListRowFfi,
        trigger: ChatListUpdateTriggerFfi,
    ) {
        controller.foldChatRow(row, trigger)
    }

    /** Builds an app state with a single running, locally signing active account. */
    private fun testAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBMemoryDrafts()),
            accountIdHexResolver = { null },
            accounts =
                listOf(stateBAccount(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    private fun unreadRow(unreadCount: ULong) =
        chatRow(
            unreadCount = unreadCount,
            lastReadTimelineAt = 50uL,
            lastReadMessageIdHex = ANCHOR_ID,
        )

    private fun readThroughTailRow() =
        chatRow(
            unreadCount = 0uL,
            lastReadTimelineAt = TAIL_AT,
            lastReadMessageIdHex = TAIL_ID,
        )

    /** Builds a member chat-list row with the given unread count and read marker. */
    private fun chatRow(
        unreadCount: ULong,
        lastReadTimelineAt: ULong?,
        lastReadMessageIdHex: String?,
    ) = stateBChatRow().copy(
        groupIdHex = GROUP_ID,
        title = "Chat",
        lastMessage =
            stateBChatPreview().copy(
                messageIdHex = TAIL_ID,
                sender = "sender",
                senderDisplayName = "Sender",
                plaintext = "hello",
                timelineAt = TAIL_AT,
            ),
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        firstUnreadMessageIdHex = TAIL_ID,
        lastReadMessageIdHex = lastReadMessageIdHex,
        lastReadTimelineAt = lastReadTimelineAt,
        activitySortAt = TAIL_AT,
        updatedAt = TAIL_AT,
        lifecycleState = dev.ipf.marmotkit.GroupLifecycleStateFfi.STABLE,
    )

    private companion object {
        private const val ACCOUNT_REF = "alice"
        private const val ACCOUNT_ID = "account-alice"
        private const val GROUP_ID = "group-unread"
        private const val TAIL_AT_SECONDS = 200L
        private val TAIL_AT = TAIL_AT_SECONDS.toULong()
        private val TAIL_ID = "c".repeat(64)
        private val ANCHOR_ID = "a".repeat(64)
    }
}
