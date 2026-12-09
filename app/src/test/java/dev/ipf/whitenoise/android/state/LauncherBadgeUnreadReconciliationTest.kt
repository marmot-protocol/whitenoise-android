package dev.ipf.whitenoise.android.state

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LauncherBadgeUnreadReconciliationTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    @Test
    fun finalUnreadMarkAllReadCancelsTheActiveConversationCard() {
        manager.cancelAll()
        NotificationChannels.ensureChannels(context)
        val unreadRow = chatRow(unreadCount = 1uL, lastReadMessageIdHex = null)
        val readRow = chatRow(unreadCount = 0uL, lastReadMessageIdHex = MESSAGE_ID)
        val notificationKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID)
        manager.notify(
            notificationKey.tag,
            notificationKey.id,
            NotificationCompat
                .Builder(context, NotificationChannelSpec.GROUP_MESSAGES.id)
                .setSmallIcon(R.drawable.ic_stat_whitenoise)
                .setContentTitle("Unread message")
                .build(),
        )
        val fixture = NotificationBootstrapTestFixture(context, markReadRow = readRow)
        val controller =
            ChatsController(
                appState = fixture.appState,
                initialAccountRef = ACCOUNT_REF,
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        try {
            runBlocking {
                fixture.ensureNotificationRuntimeStarted()
                assertTrue(controller.markAllRead(chatListItem(unreadRow)))
            }
            assertEquals(1, fixture.markReadCalls.get())
            assertTrue(manager.activeNotifications.isEmpty())
        } finally {
            controller.onCleared()
            fixture.close()
            manager.cancelAll()
        }
    }

    private fun chatListItem(row: ChatListRowFfi) =
        ChatListItem(
            group = group(),
            latest = null,
            otherMemberAccount = null,
            memberCount = 1,
            memberSnapshot = null,
            projection = row,
        )

    /** Creates an account-scoped row for launcher badge reconciliation without network state. */
    private fun chatRow(
        unreadCount: ULong,
        lastReadMessageIdHex: String?,
    ) = stateBChatRow().copy(
        groupIdHex = GROUP_ID,
        title = "Chat",
        groupName = "Chat",
        lastMessage =
            stateBChatPreview().copy(
                messageIdHex = MESSAGE_ID,
                sender = "sender",
                senderDisplayName = "Sender",
                plaintext = "hello",
            ),
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        firstUnreadMessageIdHex = MESSAGE_ID.takeIf { unreadCount > 0uL },
        lastReadMessageIdHex = lastReadMessageIdHex,
        lastReadTimelineAt = 100uL.takeIf { lastReadMessageIdHex != null },
        activitySortAt = 100uL,
        updatedAt = 100uL,
        conversationKind = ChatConversationKindFfi.GROUP,
    )

    private fun group() =
        stateBGroupRecord().copy(
            groupIdHex = GROUP_ID,
            protocolProfile = dev.ipf.marmotkit.AppProtocolProfileFfi.LEGACY,
            endpoint = "endpoint-$GROUP_ID",
            name = "Chat",
            relays = emptyList(),
            nostrGroupIdHex = "nostr-$GROUP_ID",
            encryptedMedia =
                stateBEncryptedMedia().copy(
                    defaultBlobEndpoints =
                        listOf(
                            AppBlobEndpointFfi(
                                locatorKind = "blossom-v1",
                                baseUrl = "https://blossom.primal.net",
                            ),
                        ),
                ),
        )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val GROUP_ID = "2".repeat(64)
        val MESSAGE_ID = "3".repeat(64)
    }
}
