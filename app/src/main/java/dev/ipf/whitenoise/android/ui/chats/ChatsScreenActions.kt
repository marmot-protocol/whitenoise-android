package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.ChatListItem

/** The chat screen's own operations that its rows and bars call. */
internal interface ChatsScreenActions {
    fun visibleRowIdOf(item: ChatListItem): String

    fun pinnedIndexOf(item: ChatListItem): Int?

    fun clearChatSelection()

    fun recordOpenedSearch(entry: GlobalSearchRecent)

    fun presentVisibleListProfile(npub: String)
}

/**
 * Returns one instance for the life of the screen that forwards each call to [latest].
 *
 * The screen builds [latest] on every composition. Passing a reference to each local function
 * instead would make the compiler memoize every one against everything it captures, all inside
 * the screen's single composable method.
 */
@Composable
internal fun rememberLatestChatsScreenActions(latest: ChatsScreenActions): ChatsScreenActions {
    val current = rememberUpdatedState(latest)
    return remember(current) { LatestChatsScreenActions(current) }
}

private class LatestChatsScreenActions(
    private val current: State<ChatsScreenActions>,
) : ChatsScreenActions {
    override fun visibleRowIdOf(item: ChatListItem): String = current.value.visibleRowIdOf(item)

    override fun pinnedIndexOf(item: ChatListItem): Int? = current.value.pinnedIndexOf(item)

    override fun clearChatSelection() = current.value.clearChatSelection()

    override fun recordOpenedSearch(entry: GlobalSearchRecent) = current.value.recordOpenedSearch(entry)

    override fun presentVisibleListProfile(npub: String) = current.value.presentVisibleListProfile(npub)
}
