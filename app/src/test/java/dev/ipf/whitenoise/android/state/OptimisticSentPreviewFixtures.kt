package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ChatPinStateFfi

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
            draftStore = DraftStore(StateBMemoryDrafts()),
            accountIdHexResolver = { null },
            accounts =
                listOf(stateBAccount(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    fun row(
        groupId: String,
        title: String,
        activityAt: ULong,
    ): ChatListRowFfi =
        stateBChatRow().copy(
            groupIdHex = groupId,
            title = title,
            groupName = title,
            lastMessage =
                preview(
                    "message-$groupId",
                    "last $groupId",
                    activityAt,
                    ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                ),
            activitySortAt = activityAt,
            updatedAt = activityAt,
        )

    /** This row with [messageId] as its last message at the row's own activity time. */
    fun ChatListRowFfi.withLast(
        messageId: String,
        plaintext: String,
        deliveryState: ChatListMessageDeliveryStateFfi,
    ): ChatListRowFfi = copy(lastMessage = preview(messageId, plaintext, activitySortAt, deliveryState))

    fun ChatsController.firstPreview(): ChatListMessagePreviewFfi? = items.first().projection?.lastMessage

    fun ChatsController.singlePreview(): ChatListMessagePreviewFfi? = items.single().projection?.lastMessage

    fun ChatsController.lastPreview(): ChatListMessagePreviewFfi? = items.last().projection?.lastMessage

    /** Builds a chat-list preview of a self-sent message with the given text, timestamp and delivery state. */
    fun preview(
        messageId: String,
        plaintext: String,
        timelineAt: ULong,
        deliveryState: ChatListMessageDeliveryStateFfi = ChatListMessageDeliveryStateFfi.PENDING,
    ): ChatListMessagePreviewFfi =
        stateBChatPreview().copy(
            messageIdHex = messageId,
            sender = ACCOUNT_ID,
            plaintext = plaintext,
            timelineAt = timelineAt,
            deliveryState = deliveryState,
        )

    const val ACCOUNT_REF = "alice"
    const val ACCOUNT_ID = "alice-id"
}
