package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures

/**
 * A shared group's local chat list row: named group, last message and optional unread count. The message is stamped
 * when the fixture is built, so the row reads "now" in any time zone or year, like the chat row screenshot fixtures.
 */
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
            ),
    )
}

/** [chat] as the profile's shared-group row, titled like the chat list. */
internal fun sharedGroupRow(chat: ChatListItem): PersonSharedGroupRow {
    val title = checkNotNull(chat.projection).title
    return PersonSharedGroupRow(chat.id, title, chat)
}
