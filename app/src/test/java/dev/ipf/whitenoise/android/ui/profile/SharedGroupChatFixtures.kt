package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures

/** A fixed day in the past, so the row timestamp reads the same on every run. */
private const val SHARED_GROUP_MESSAGE_AT = 1_767_225_600uL

/** A shared group's local chat list row: named group, last message, fixed timestamp and optional unread count. */
internal fun sharedGroupChat(
    id: String,
    title: String,
    preview: String,
    unread: Boolean = false,
): ChatListItem {
    val base = ChatRowPortFixtures.item(unread = unread, preview = preview)
    val projection = checkNotNull(base.projection)
    return base.copy(
        group =
            base.group.copy(groupIdHex = id, name = title, nostrGroupIdHex = "nostr-$id", endpoint = "endpoint-$id"),
        projection =
            projection.copy(
                groupIdHex = id,
                title = title,
                groupName = title,
                lastMessage = projection.lastMessage?.copy(timelineAt = SHARED_GROUP_MESSAGE_AT),
            ),
    )
}

/** [chat] as the profile's shared-group row, titled like the chat list. */
internal fun sharedGroupRow(chat: ChatListItem): PersonSharedGroupRow =
    PersonSharedGroupRow(chat.id, checkNotNull(chat.projection).title, chat)
