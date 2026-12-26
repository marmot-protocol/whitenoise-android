package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.heldRowsPartial
import dev.ipf.whitenoise.android.state.loadedRowFolderIds
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.chats.memberBasedFolderPending
import kotlinx.coroutines.flow.update
import java.util.Locale

/**
 * Computes memoized folder management rows using a single precomputed muted-chat set instead of nested scans. While
 * shown, an account with a folder that only filters loaded rows asks the chat list to read every chat, and that
 * folder is marked partial until those chats are held.
 */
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
    val partialIds = rememberPartialCountFolderIds(appState, accountRef, storeState, smartFolderFacts)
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
        partialIds,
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
                countPartial = folder.id in partialIds,
            )
        }
    }
}

/**
 * The folders whose counts are lower bounds. A folder that only filters loaded rows can count only the chats the list
 * holds, so while these counts are shown and the account has one, the list reads every chat (#6387), and leaving
 * releases it.
 */
@Composable
private fun rememberPartialCountFolderIds(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    storeState: Any,
    smartFolderFacts: SmartFolderAccountFacts,
): Set<String> {
    val loadedRowIds =
        remember(storeState, accountRef, smartFolderFacts) {
            accountRef?.let { appState.chatFolderPreferences.loadedRowFolderIds(it, smartFolderFacts) }.orEmpty()
        }
    val controller = appState.chatsController
    val needsEveryChat = loadedRowIds.isNotEmpty()
    DisposableEffect(controller, needsEveryChat) {
        val demand = controller?.folderSource?.countDemand?.takeIf { needsEveryChat }
        demand?.update { it + 1 }
        onDispose { demand?.update { it - 1 } }
    }
    val heldRowsPartial = controller?.heldRowsPartial() == true
    val activeChats = appState.chatListItems
    val archivedChats = appState.archivedChatListItems
    return remember(loadedRowIds, heldRowsPartial, activeChats, archivedChats, accountRef) {
        val ruleOf = { id: String -> accountRef?.let { appState.chatFolderPreferences.folderRule(it, id) } }
        partialCountFolderIds(loadedRowIds, heldRowsPartial, ruleOf, activeChats, archivedChats)
    }
}

/**
 * The [loadedRowIds] folders whose counts are lower bounds: all of them while the held rows may be missing chats
 * ([heldRowsPartial]), otherwise those whose people rule still waits for a held chat's members to load.
 */
internal fun partialCountFolderIds(
    loadedRowIds: Set<String>,
    heldRowsPartial: Boolean,
    ruleOf: (folderId: String) -> ChatFolderRule?,
    activeChats: List<ChatListItem>,
    archivedChats: List<ChatListItem>,
): Set<String> =
    if (heldRowsPartial) {
        loadedRowIds
    } else {
        loadedRowIds.filterTo(HashSet()) { id ->
            val rule = ruleOf(id)
            memberBasedFolderPending(rule, chatFolderSource(rule, activeChats, archivedChats))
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
