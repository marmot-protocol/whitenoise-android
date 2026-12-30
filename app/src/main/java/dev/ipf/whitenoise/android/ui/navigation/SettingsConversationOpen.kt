package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTransitions
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState

/**
 * How [item] opens from the Settings page in front. An agent's page lists the chats both are in, so Back from one of
 * them returns to that page. Every other page that opens a chat, such as Support, leaves Settings behind.
 */
internal fun MainShellStateHolder.settingsConversationEvent(item: ChatListItem): ShellNavEvent {
    val agentPage = agentPageInFront
    return if (agentPage != null) {
        // A new context: the one of a chat that is still open beside Settings can point at a message of that chat.
        val open = ConversationOpenContext(openedFromAgent = agentPage.arg)
        ShellNavEvent.OpenConversation(conversationRoute(item, open))
    } else {
        // The chat open so far may come from an agent's page. This one does not.
        val open = selectedChatOpenContext.value.copy(openedFromAgent = null)
        ShellNavEvent.JumpToConversation(conversationRoute(item, open))
    }
}

/**
 * Where Back leads from the open conversation. In a window where the chat fills the screen it leads to the chat list,
 * except from a chat that the agent's page in front opened: that page is what the reader left, however wide the window
 * is.
 */
internal fun MainShellStateHolder.conversationCloseEvent(panes: ChatPanes): ShellNavEvent =
    if (agentPageOpenedChat) ShellNavEvent.CloseConversation else panes.closeEvent

/**
 * Whether system Back closes the open conversation. Beside the chat list, or beside Settings opened from there, it acts
 * on the list pane instead. A chat opened from an agent's page is a step after that page, so it closes first.
 */
internal fun MainShellStateHolder.systemBackClosesConversation(panes: ChatPanes): Boolean {
    val actsOnListPane = panes.both && !agentPageOpenedChat
    return !actsOnListPane
}

/** The list pane, which leaves system Back to the conversation beside it when that is the one Back closes. */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.ListPaneBesideConversation(
    panes: ChatPanes,
    content: @Composable () -> Unit,
) {
    // Of two panes that both want Back, the one that came on screen last would get it, whichever opened the other.
    ChatPaneBackScope(shown = !(panes.both && agentPageOpenedChat), content = content)
}

/** Ends the search in this conversation whose [request] the search over all chats now owns. */
internal fun ConversationSurfaceState.endConversationSearch(request: GlobalSearchState) {
    searchOpen.value = false
    searchState.value = GlobalSearchTransitions.closeSearch(request)
}

/** Whether the open conversation was opened from the agent's page in front, not in any other way before it. */
private val MainShellStateHolder.agentPageOpenedChat: Boolean
    get() {
        val openedFrom = selectedChatOpenContext.value.openedFromAgent
        return selectedChat.value != null && openedFrom != null && openedFrom == agentPageInFront?.arg
    }

/** The Settings page in front if it is an agent's page. */
private val MainShellStateHolder.agentPageInFront: ShellRoute.Settings?
    get() = sectionState.settingsStack.lastOrNull()?.takeIf { it.detail == SettingsDetail.AgentDetails }
