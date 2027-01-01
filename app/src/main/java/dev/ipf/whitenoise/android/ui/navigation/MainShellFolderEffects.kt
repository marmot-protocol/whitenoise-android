package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ChatFolderAccountState
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.folderNeedsCompleteChatList
import dev.ipf.whitenoise.android.state.folderQueries
import dev.ipf.whitenoise.android.state.folderQuery
import dev.ipf.whitenoise.android.state.keepFoldersCurrent
import dev.ipf.whitenoise.android.state.refreshSmartFolderSummary
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts

/**
 * Keeps the shell's chat-list source, selected folder windows, native folder memberships, and Smart Folder summary
 * synchronized with the selected folder.
 */
@Composable
internal fun mainShellFolderEffects(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController,
    chatListBindAccountRef: String?,
    folderState: Map<String, ChatFolderAccountState>,
    selectedChatListFolderId: String?,
) {
    val smartFolderFacts = appState.smartFolderAccountFacts(chatListBindAccountRef)
    val completeChatList =
        remember(folderState, chatListBindAccountRef, selectedChatListFolderId, smartFolderFacts) {
            val account = chatListBindAccountRef
            val folderId = selectedChatListFolderId
            account != null &&
                folderId != null &&
                appState.chatFolderPreferences.folderNeedsCompleteChatList(account, folderId, smartFolderFacts)
        }
    SideEffect { chatsController.folderSource.complete.value = completeChatList }
    // A selected rule folder opens its own native windows so its chats load beyond the plain windows, unless the
    // plain window already is the folder.
    val selectedFolderQuery =
        remember(folderState, chatListBindAccountRef, selectedChatListFolderId, smartFolderFacts) {
            chatListBindAccountRef
                ?.let { account ->
                    selectedChatListFolderId?.let {
                        appState.chatFolderPreferences.folderQuery(account, it, smartFolderFacts)
                    }
                }?.takeUnless { it.wholeView }
        }
    SideEffect { chatsController.folderSource.folder.value = selectedFolderQuery }

    // Folder counts and members come from MarmotKit over every chat; read them again when a folder, or a chat in a
    // way folders can see, changes. The membership store coalesces bursts and drops a superseded account's read.
    val folderQueries =
        remember(folderState, chatListBindAccountRef, smartFolderFacts) {
            chatListBindAccountRef
                ?.let { appState.chatFolderPreferences.folderQueries(it, smartFolderFacts) }
                .orEmpty()
        }
    LaunchedEffect(chatsController, chatListBindAccountRef, folderQueries) {
        chatsController.keepFoldersCurrent(chatListBindAccountRef, folderQueries)
    }
    LaunchedEffect(chatsController, chatListBindAccountRef, appState.runtimeGeneration, folderState) {
        chatsController.refreshSmartFolderSummary(chatListBindAccountRef, appState.runtimeGeneration)
    }
}
