package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi

/**
 * Attaches the chat list of [account], where MDK has reported [groups], as the app does before it draws a chat. Without
 * one nobody can say that the user is in the chat, and no picture is requested (#6279): a test that waits for a request
 * waits forever, and one that expects none passes for the wrong reason. The caller clears the list.
 */
internal fun WhiteNoiseAppState.attachChatListKnowing(
    vararg groups: AppGroupRecordFfi,
    account: String = requireNotNull(activeAccountRef),
): ChatsController =
    ChatsController(this, account, memberSnapshotLoader = { _, _ -> emptyList() }).also { chats ->
        attachChatsController(chats)
        groups.forEach { chats.foldGroupRecordForTest(it) }
    }
