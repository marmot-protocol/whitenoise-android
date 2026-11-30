package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.folderMemberIds

internal data class SearchFolderContext(
    val folders: List<ChatFolder>,
    val resolveChatIds: (String) -> Set<String>,
)

/** Reuses existing folder rules for the entry's explicit account, including home before its controller binds. */
@Composable
internal fun rememberSearchFolderContext(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    titleCopy: GroupTitleCopy,
    accountRef: String?,
    activeItems: List<dev.ipf.whitenoise.android.state.ChatListItem> = controller.items,
    archivedItems: List<dev.ipf.whitenoise.android.state.ChatListItem> = controller.archivedItems,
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
    val resolve: (String) -> Set<String> =
        remember(
            storeState,
            account,
            activeItems,
            archivedItems,
            titleCopy,
            titleRevision,
            appState.chatFolderMembership?.folders,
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
                            )
                        }
                    }.orEmpty()
            }
        }
    return SearchFolderContext(folders, resolve)
}
