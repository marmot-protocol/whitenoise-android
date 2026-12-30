package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.state.ChatListItem

/**
 * How [item] opens from the Settings page in front. An agent's page lists the chats both are in, so Back from one of
 * them returns to that page. Every other page that opens a chat, such as Support, leaves Settings behind.
 */
internal fun MainShellStateHolder.settingsConversationEvent(item: ChatListItem): ShellNavEvent =
    if (sectionState.settingsStack.lastOrNull()?.detail == SettingsDetail.AgentDetails) {
        // A new context: the one of a chat that is still open beside Settings can point at a message of that chat.
        ShellNavEvent.OpenConversation(conversationRoute(item, ConversationOpenContext()))
    } else {
        ShellNavEvent.JumpToConversation(conversationRoute(item, selectedChatOpenContext.value))
    }
