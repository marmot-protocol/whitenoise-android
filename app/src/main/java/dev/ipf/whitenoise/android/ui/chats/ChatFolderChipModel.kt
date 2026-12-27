package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.LoadedFolderCount
import dev.ipf.whitenoise.android.state.LoadedFolderRows
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.heldRowsPartial
import dev.ipf.whitenoise.android.state.loadedRowFolderIds
import dev.ipf.whitenoise.android.state.returnChatListToTop
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts

/** Restore the newest plain windows before an advanced folder pages its own windows instead of these. */
internal suspend fun ChatsController.returnSmartFolderWindowsToTop() {
    returnChatListToTop(ChatListViewFfi.CHATS)
    returnChatListToTop(ChatListViewFfi.ARCHIVED)
}

/**
 * One configured folder chip. The unchanged Chats configuration can also represent
 * the unfiltered root, avoiding a duplicate All chats chip until Chats changes.
 * [customLabel] is the stored folder name; when empty and [systemKind] is
 * set, the chip renders that default's localized label instead.
 */
internal data class ChatFolderChipModel(
    val folderId: String,
    val systemKind: SystemFolderKind?,
    val customLabel: String,
    val trailingCount: Int,
    val pending: Boolean = false,
    val unfilteredHome: Boolean = false,
    val unfilteredScope: Boolean = unfilteredHome,
)

/**
 * The chat list's folder chips for the active account. A member-rule folder whose rosters are still resolving shows
 * as pending, and a folder that only filters held rows stays visible while those rows may be missing chats (#6387).
 * Counts MarmotKit does not answer are evaluated on a worker (#6474), so the chips keep their previous counts until a
 * round ends, and the caller recomposes only when a chip changes.
 */
@Composable
internal fun rememberChatFolderChipModels(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    folderContext: SearchFolderContext,
    folderStoreState: Any,
    selectedFolderId: String?,
): List<ChatFolderChipModel> {
    val accountFolders = folderContext.folders
    val accountRef = appState.activeAccountRef
    val matched = folderContext.rows ?: return emptyList()
    val smartFolderFacts = appState.smartFolderAccountFacts(accountRef)
    val loadedRowFolderIds =
        remember(folderStoreState, accountRef, smartFolderFacts) {
            accountRef?.let { appState.chatFolderPreferences.loadedRowFolderIds(it, smartFolderFacts) }.orEmpty()
        }
    val activeItems = controller.items
    val archivedItems = controller.archivedItems
    val accountIdHex = appState.activeAccount?.accountIdHex
    val rows =
        remember(matched.active, matched.archived, accountIdHex, activeItems, archivedItems) {
            LoadedFolderRows(matched.active, matched.archived, accountIdHex, activeItems, archivedItems)
        }
    val counts =
        rememberChatFolderCounts(
            appState,
            controller,
            accountRef,
            accountFolders,
            folderStoreState,
            rows,
            loadedRowFolderIds,
            matched.titles,
        )
    val heldRowsPartial = controller.heldRowsPartial()
    val activeChatsHeld = activeItems.isNotEmpty()
    val chips =
        remember(accountFolders, folderStoreState, counts, selectedFolderId, heldRowsPartial, activeChatsHeld) {
            val preferences = appState.chatFolderPreferences
            derivedStateOf {
                chatFolderChipModels(
                    folders = accountFolders,
                    activeChatsHeld = activeChatsHeld,
                    ruleOf = { id -> accountRef?.let { preferences.folderRule(it, id) } },
                    countOf = counts::count,
                    excludedOf = { id -> accountRef?.let { preferences.excludedChats(it, id) }.orEmpty() },
                    selectedFolderId = selectedFolderId,
                    partialFolderIds = if (heldRowsPartial) loadedRowFolderIds else emptySet(),
                )
            }
        }
    return chips.value
}

/**
 * Derives the visible chip row from the folder store: the user's configured order, hiding empty folders unless their
 * settings opt in to keeping them visible. The selected folder stays represented while empty so its filter remains
 * visible and explicit, and so does each of [partialFolderIds], whose loaded rows may be missing the chats it holds.
 * Each folder's chats, unread badge and pending rosters come from [countOf]. A folder with only its first page counted
 * stays until the rest proves it empty. A folder not counted at all stays out rather than showing and then leaving,
 * except the unfiltered Chats folder, which holds every active chat.
 */
internal fun chatFolderChipModels(
    folders: List<ChatFolder>,
    activeChatsHeld: Boolean,
    ruleOf: (folderId: String) -> ChatFolderRule?,
    countOf: (folderId: String) -> LoadedFolderCount?,
    selectedFolderId: String? = null,
    excludedOf: (String) -> Set<String> = { emptySet() },
    partialFolderIds: Set<String> = emptySet(),
): List<ChatFolderChipModel> =
    folders
        .sortedBy { it.order }
        .mapNotNull { folder ->
            val count = countOf(folder.id)
            val pending = count?.pending == true
            val unfilteredScope =
                folder.systemKind == SystemFolderKind.CHATS &&
                    ruleOf(folder.id) == ChatFolderRule(includeAll = true, includeMuted = true) &&
                    excludedOf(folder.id).isEmpty()
            val holdsChats = count?.let { it.chats > 0 } ?: (unfilteredScope && activeChatsHeld)
            // Rows that are not loaded (#6387) or not counted yet may hold the folder's chats.
            val mayHoldMore = folder.id in partialFolderIds || count?.firstPageOnly == true
            val shownWhenEmpty = folder.showWhenEmpty || mayHoldMore || folder.id == selectedFolderId
            if (!holdsChats && !shownWhenEmpty && !pending) {
                null
            } else {
                ChatFolderChipModel(
                    folderId = folder.id,
                    systemKind = folder.systemKind,
                    customLabel = folder.name,
                    trailingCount = count?.unread ?: 0,
                    pending = pending,
                    unfilteredHome = unfilteredScope && folder.sort == ChatFolderSort.RECENT,
                    unfilteredScope = unfilteredScope,
                )
            }
        }
