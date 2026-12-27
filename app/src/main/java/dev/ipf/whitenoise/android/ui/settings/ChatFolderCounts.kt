package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.LoadedFolderRows
import dev.ipf.whitenoise.android.state.LoadedFolderTitles
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.loadedRowFolderIds
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.chats.rememberChatFolderCounts
import kotlinx.coroutines.flow.update

/**
 * The folder management rows. MarmotKit's counts show at once and the others are evaluated from the loaded rows on a
 * worker (#6474), keeping the previous count until a new one is ready. While shown, an account with a folder that only
 * filters held rows asks the chat list to read every chat, and that folder's count is marked a lower bound until it
 * can be exact, as is a count whose first evaluation has not ended.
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
    val accountIdHex = appState.activeAccount?.accountIdHex
    val smartFolderFacts = appState.smartFolderAccountFacts(accountRef)
    val loadedRowIds = rememberEveryChatCountDemand(appState, accountRef, storeState, smartFolderFacts)
    val counts =
        rememberChatFolderCounts(
            appState = appState,
            controller = appState.chatsController,
            accountRef = accountRef,
            folders = folders,
            storeState = storeState,
            rows =
                remember(activeChats, archivedChats, accountIdHex) {
                    LoadedFolderRows(activeChats, archivedChats, accountIdHex)
                },
            loadedRowFolderIds = loadedRowIds,
            titles = LoadedFolderTitles(groupTitleCopy, profileRevision),
        )
    val items =
        remember(folders, counts) {
            derivedStateOf {
                folders.map { folder ->
                    val count = counts.count(folder.id)
                    ChatFolderManageItem(
                        id = folder.id,
                        name = folder.name,
                        systemKind = folder.systemKind,
                        chatCount = count?.chats ?: 0,
                        canMoveUp = folders.firstOrNull()?.id != folder.id,
                        canMoveDown = folders.lastOrNull()?.id != folder.id,
                        description = folder.description,
                        countPartial = count?.lowerBound ?: true,
                    )
                }
            }
        }
    return items.value
}

/**
 * The account's folders that only filter held rows. A held-row count covers only the chats the list holds, so while
 * these counts are shown and the account has such a folder, the list reads every chat (#6387), and leaving releases it.
 */
@Composable
private fun rememberEveryChatCountDemand(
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
    return loadedRowIds
}
