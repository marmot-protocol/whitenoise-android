@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import dev.ipf.whitenoise.android.state.ChatsController

/**
 * Tells [chats] whether its list is on screen, and hands a closed conversation back to it.
 *
 * Freshness model for #6: the chat-list subscription stays bound while a conversation covers the list (returning
 * shows the current list instantly, no reload), but its recompute is paused so account-wide list projection doesn't
 * contend with the conversation's own streams on the heaviest nav path. The subscription keeps draining updates into
 * the controller's maps throughout, and one recompute flushes on return, or as soon as a drag starts uncovering it.
 *
 * [onReturned] gives search focus back when the conversation closes ([conversationReturned]). Uncovering the list
 * beside an open chat, or switching chats beside the list, is not a return.
 */
@Composable
internal fun ChatListVisibilityEffects(
    chats: ChatsController,
    panes: ChatPanes,
    stops: ChatPaneStops,
    conversationReturned: Boolean,
    returnHead: MutableState<ChatListReturnHeadSnapState>,
    onReturned: () -> Unit,
) {
    val listVisible = panes.listShown || stops.dragging
    LaunchedEffect(chats, listVisible) {
        chats.setChatListVisible(listVisible)
        if (listVisible) {
            if (conversationReturned && !panes.both) onReturned()
            returnHead.value = onChatListBecameVisible(returnHead.value)
        }
    }
    // Beside the list a close leaves the list visible, so the visibility effect above does not
    // rerun. Each layout has one owner of the return, which keeps it to one per close.
    LaunchedEffect(chats, conversationReturned) {
        if (conversationReturned && panes.both) onReturned()
    }
}
