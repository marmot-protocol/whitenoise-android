package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ChatPinStateFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/** Chat-list rows and controllers shared by the optimistic sent-preview tests. */
internal object OptimisticSentPreviewFixtures {
    /** Builds the default-account chat-list fixture with the supplied authoritative rows. */
    fun controllerWithRows(vararg rows: ChatListRowFfi): ChatsController = controllerWithRows(appState(), *rows)

    /** Builds a chat-list fixture sharing [appState] so retained conversation state can be asserted. */
    fun controllerWithRows(
        appState: WhiteNoiseAppState,
        vararg rows: ChatListRowFfi,
    ): ChatsController {
        val controller = ChatsController(appState)
        ChatsController::class.java
            .getDeclaredField("accountRef")
            .apply { isAccessible = true }
            .set(controller, ACCOUNT_REF)
        controller.setChatListVisible(false)
        rows.reversed().forEach(controller::applyChatListRow)
        controller.setChatListVisible(true)
        return controller
    }

    fun replaceRows(
        controller: ChatsController,
        rows: List<ChatListRowFfi>,
    ) {
        controller.replaceChatRows(rows, null)
    }

    fun applySubscriptionChatListRow(
        controller: ChatsController,
        row: ChatListRowFfi,
        trigger: ChatListUpdateTriggerFfi,
    ) {
        controller.foldChatRow(row, trigger)
    }

    fun applyPinState(
        controller: ChatsController,
        orderedGroupIds: List<String>,
    ) {
        controller.applyPinState(ChatPinStateFfi(orderedGroupIds))
    }

    @Suppress("UNCHECKED_CAST")
    fun backingRows(controller: ChatsController): Map<String, ChatListRowFfi> =
        (
            ChatsController::class.java
                .getDeclaredField("chatRowsByGroup")
                .apply { isAccessible = true }
                .get(controller) as Map<String, ChatListRowFfi>
        ).toMap()

    /** Builds an app state with a single active running account for preview ordering tests. */
    fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(OptimisticPreviewDraftPersistence()),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_REF,
                        accountIdHex = ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_REF,
        )

    fun row(
        groupId: String,
        title: String,
        activityAt: ULong,
    ): ChatListRowFfi =
        ChatListRowFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            unreadMentionCount = 0uL,
            unreadMention = false,
            groupIdHex = groupId,
            archived = false,
            pendingConfirmation = false,
            title = title,
            groupName = title,
            avatarUrl = null,
            avatar = null,
            lastMessage =
                preview(
                    "message-$groupId",
                    "last $groupId",
                    activityAt,
                    ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                ),
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            conversationCreatedAt = 0uL,
            activitySortAt = activityAt,
            updatedAt = activityAt,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            manuallyMarkedUnread = false,
            conversationKind = ChatConversationKindFfi.UNKNOWN,
            muted = false,
            mutedUntilMs = null,
            pinned = false,
            pinnedPosition = null,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
            disbanding = false,
            disbandRequest = null,
        )

    /** Builds a chat-list preview of a self-sent message with the given text, timestamp and delivery state. */
    fun preview(
        messageId: String,
        plaintext: String,
        timelineAt: ULong,
        deliveryState: ChatListMessageDeliveryStateFfi = ChatListMessageDeliveryStateFfi.PENDING,
    ): ChatListMessagePreviewFfi =
        ChatListMessagePreviewFfi(
            retentionSeconds = null,
            retentionExpiresAt = null,
            messageIdHex = messageId,
            sender = ACCOUNT_ID,
            senderDisplayName = null,
            plaintext = plaintext,
            contentTokens =
                MarkdownDocumentFfi(
                    truncated = false,
                    blocks = emptyList(),
                    blankLinesBefore = ByteArray(0),
                ),
            kind = 9uL,
            timelineAt = timelineAt,
            deleted = false,
            deletionSource = DeletionSourceFfi.UNKNOWN,
            attachmentKind = null,
            attachmentCount = 0u,
            groupSystem = null,
            deliveryState = deliveryState,
            sticker = null,
        )

    const val ACCOUNT_REF = "alice"
    const val ACCOUNT_ID = "alice-id"

    private class OptimisticPreviewDraftPersistence : DraftPersistence {
        private val values = mutableMapOf<String, String>()

        override fun read(): Map<String, String> = values.toMap()

        override fun write(
            key: String,
            value: String?,
        ) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }
}
