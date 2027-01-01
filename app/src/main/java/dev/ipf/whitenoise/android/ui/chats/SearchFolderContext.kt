package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderQuery
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.LoadedFolderRows
import dev.ipf.whitenoise.android.state.LoadedFolderTitles
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.folderMemberIds
import dev.ipf.whitenoise.android.state.folderQuery
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts

/** The rows an entry's folders are matched over, and the titles their rules match, for counting off the main thread. */
internal data class SearchFolderRows(
    val active: List<ChatListItem>,
    val archived: List<ChatListItem>,
    val titles: LoadedFolderTitles,
)

/** An account's folders, their members resolved on demand, and the inputs their counts are evaluated from. */
internal data class SearchFolderContext(
    val folders: List<ChatFolder>,
    val rows: SearchFolderRows? = null,
    val resolveChatIds: (String) -> Set<String>,
)

/** Reuses existing folder rules for the entry's explicit account, including home before its controller binds. */
@Composable
internal fun rememberSearchFolderContext(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    titleCopy: GroupTitleCopy,
    accountRef: String?,
    activeItems: List<ChatListItem> = controller.items,
    archivedItems: List<ChatListItem> = controller.archivedItems,
): SearchFolderContext {
    val storeState by appState.chatFolderPreferences.state.collectAsState()
    val account = accountRef
    val folders = remember(storeState, account) { account?.let(appState.chatFolderPreferences::foldersFor).orEmpty() }
    val titleRules =
        remember(storeState, account, folders) {
            account != null &&
                folders.any { folder ->
                    val rule = appState.chatFolderPreferences.folderRule(account, folder.id)
                    rule?.smartFilter != null || !rule?.keyword.isNullOrBlank()
                }
        }
    // Only keyword and smart rules match on chat titles; other rules must not recompose the caller on profile updates.
    val titleRevision = if (titleRules) appState.profileRevisionForCompose else null
    val smartFolderFacts = appState.smartFolderAccountFacts(account)
    // Compares the lists by identity: comparing their rows would walk them here.
    val heldRows = LoadedFolderRows(activeItems, archivedItems, account)
    val resolve: (String) -> Set<String> =
        remember(
            storeState,
            account,
            heldRows,
            titleCopy,
            titleRevision,
            appState.chatFolderMembership?.folders,
            smartFolderFacts,
        ) {
            { folderId ->
                account
                    ?.let { owner ->
                        // MarmotKit's answer covers every chat, loaded or not; loaded rows answer until it lands.
                        appState.folderMemberIds(owner, folderId) {
                            val rule = appState.chatFolderPreferences.folderRule(owner, folderId)
                            val items = chatFolderSource(rule, activeItems, archivedItems)
                            val mutedIds =
                                items.filter { it.engineMuted() }.mapTo(mutableSetOf()) { it.group.groupIdHex }
                            chatFolderChatIds(
                                items = items,
                                manualChatIds = appState.chatFolderPreferences.membershipFor(owner, folderId),
                                excludedChatIds = appState.chatFolderPreferences.excludedChats(owner, folderId),
                                rule = rule,
                                activeAccountIdHex = appState.accounts.firstOrNull { it.label == owner }?.accountIdHex,
                                isMuted = { it in mutedIds },
                                displayTitle = { chatListItemDisplayTitle(it, appState, titleCopy) },
                                accountFacts = smartFolderFacts,
                            )
                        }
                    }.orEmpty()
            }
        }
    val rows = SearchFolderRows(activeItems, archivedItems, LoadedFolderTitles(titleCopy, titleRevision))
    return SearchFolderContext(folders, rows, resolve)
}

/** Memoizes the selected folder's native query with current account-wide Smart Folder facts. */
@Composable
internal fun rememberSelectedFolderQuery(
    appState: WhiteNoiseAppState,
    folderStoreState: Any,
    selectedFolder: ChatFolder?,
): ChatFolderQuery? {
    val account = appState.activeAccountRef
    val smartFolderFacts = appState.smartFolderAccountFacts(account)
    return remember(folderStoreState, account, selectedFolder, smartFolderFacts) {
        selectedFolder?.let { folder ->
            account?.let { owner -> appState.chatFolderPreferences.folderQuery(owner, folder.id, smartFolderFacts) }
        }
    }
}
