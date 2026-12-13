package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi

/**
 * The chat-list row a newly opened conversation starts from. The open item can be a copy taken
 * while the list was debounced or hidden, before newer messages arrived; the same account's
 * backing row is current, so the unread line freezes at the boundary the user actually reached.
 */
internal fun conversationEntryChatListRow(
    openChat: ChatListItem,
    chatsController: ChatsController,
    accountRef: String,
): ChatListRowFfi? =
    chatsController
        .takeIf { it.accountRef == accountRef }
        ?.let { it.chatRowsByGroup[it.chatRowKey(openChat.group.groupIdHex)] }
        ?: openChat.projection

/**
 * Starts the controller for [openChat] from its entry chat-list row, whose latest message seeds the first frame
 * on chat-list and non-chat-list opens alike.
 */
internal fun WhiteNoiseAppState.openConversationController(
    openChat: ChatListItem,
    chatsController: ChatsController,
    accountRef: String,
    copy: ConversationControllerCopy,
): ConversationController {
    val entryChatListRow = conversationEntryChatListRow(openChat, chatsController, accountRef)
    return ConversationController(
        appState = this,
        initialGroup = conversationSourceGroup(openChat, accountRef),
        initialMemberSnapshot =
            openChat.memberSnapshot ?: cachedGroupMemberSnapshot(accountRef, openChat.group.groupIdHex),
        initialChatListRow = entryChatListRow,
        initialInviteConfirmationUnresolved = openChat.inviteConfirmationUnresolved,
        initialIsDm = openChat.isDm(),
        initialTimelinePreview = entryChatListRow?.lastMessage,
        accountRefOverride = accountRef.takeIf { it != activeAccountRef },
        startOnConstruction = true,
        copy = copy,
    )
}
