package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import java.util.Locale

/** Computes memoized folder management rows using a single precomputed muted-chat set instead of nested scans. */
@Composable
internal fun rememberChatFolderManageItems(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    folders: List<ChatFolder>,
    storeState: Any,
    profileRevision: Any,
    groupTitleCopy: GroupTitleCopy,
): List<ChatFolderManageItem> {
    val activeChats = appState.chatListItems
    val archivedChats = appState.archivedChatListItems
    val activeAccountIdHex = appState.activeAccount?.accountIdHex
    val nativeFolders = appState.chatFolderMembership?.folders
    val smartFolderFacts = appState.smartFolderAccountFacts(accountRef)
    val mutedIds = remember(activeChats, archivedChats) { precomputeMutedChatIds(activeChats, archivedChats) }
    return remember(
        folders,
        storeState,
        accountRef,
        activeChats,
        archivedChats,
        activeAccountIdHex,
        profileRevision,
        groupTitleCopy,
        nativeFolders,
        smartFolderFacts,
        mutedIds,
    ) {
        folders.map { folder ->
            ChatFolderManageItem(
                id = folder.id,
                name = folder.name,
                systemKind = folder.systemKind,
                chatCount =
                    folderChatCount(
                        folder = folder,
                        appState = appState,
                        accountRef = accountRef,
                        mutedIds = mutedIds,
                        accountFacts = smartFolderFacts,
                        displayTitle = { chatListItemDisplayTitle(it, appState, groupTitleCopy) },
                    ),
                canMoveUp = folders.firstOrNull()?.id != folder.id,
                canMoveDown = folders.lastOrNull()?.id != folder.id,
                description = folder.description,
            )
        }
    }
}

/** Precomputes muted group IDs once across active and archived chats so folder counts check mute state in O(1). */
internal fun precomputeMutedChatIds(
    activeChats: List<ChatListItem>,
    archivedChats: List<ChatListItem>,
): Set<String> =
    buildSet {
        activeChats.forEach { if (it.engineMuted()) add(it.group.groupIdHex) }
        archivedChats.forEach { if (it.engineMuted()) add(it.group.groupIdHex) }
    }

/** Number of chats the folder currently holds: MarmotKit's count over every chat, or the loaded rows it matches. */
@Suppress("LongParameterList")
private fun folderChatCount(
    folder: ChatFolder,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    mutedIds: Set<String>,
    accountFacts: SmartFolderAccountFacts,
    displayTitle: (ChatListItem) -> String,
): Int {
    if (accountRef == null) return 0
    return appState.nativeFolderMembership(accountRef, folder.id)?.ids?.size ?: run {
        val rule = appState.chatFolderPreferences.folderRule(accountRef, folder.id)
        val source = chatFolderSource(rule, appState.chatListItems, appState.archivedChatListItems)
        val ids =
            chatFolderChatIds(
                items = source,
                manualChatIds = appState.chatFolderPreferences.membershipFor(accountRef, folder.id),
                excludedChatIds = appState.chatFolderPreferences.excludedChats(accountRef, folder.id),
                rule = rule,
                activeAccountIdHex = appState.activeAccount?.accountIdHex,
                isMuted = { groupIdHex -> groupIdHex in mutedIds },
                displayTitle = displayTitle,
                accountFacts = accountFacts,
            )
        source.count { it.group.groupIdHex.lowercase(Locale.ROOT) in ids }
    }
}
