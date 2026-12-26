package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.FolderTruth
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.core.smartFolderMatches
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.heldRowsMayMissChats
import dev.ipf.whitenoise.android.state.loadedRowFolderIds
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.chats.memberBasedFolderPending
import kotlinx.coroutines.flow.update
import java.util.Locale

/**
 * Computes memoized folder management rows using a single precomputed muted-chat set instead of nested scans. While
 * shown, an account with a folder that only filters held rows asks the chat list to read every chat, and that
 * folder's count is marked a lower bound until it can be exact.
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
    val loadedRowIds = rememberEveryChatCountDemand(appState, accountRef, storeState, smartFolderFacts)
    val rowsMayMissChats = appState.chatsController?.heldRowsMayMissChats() == true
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
        loadedRowIds,
        rowsMayMissChats,
    ) {
        val title = { item: ChatListItem -> chatListItemDisplayTitle(item, appState, groupTitleCopy) }
        folders.map { folder ->
            val heldRowFolder = folder.id in loadedRowIds
            val count =
                folderChatCount(folder, appState, accountRef, mutedIds, smartFolderFacts, title) { rule, rows, placed ->
                    heldRowFolder &&
                        rows.heldRowCountIsLowerBound(rowsMayMissChats, rule, placed, smartFolderFacts, title)
                }
            ChatFolderManageItem(
                id = folder.id,
                name = folder.name,
                systemKind = folder.systemKind,
                chatCount = count.chats,
                canMoveUp = folders.firstOrNull()?.id != folder.id,
                canMoveDown = folders.lastOrNull()?.id != folder.id,
                description = folder.description,
                countPartial = count.lowerBound,
            )
        }
    }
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

/**
 * Whether a held-row folder's count over these rows is only a lower bound: the held rows may still miss chats
 * ([rowsMayMissChats]), or [rule] cannot yet judge a held chat it could still add, one not [placed] in or out by
 * hand. That is a people rule waiting for the chat's members, or an automatic rule that evaluates the chat as unknown
 * with the evaluation that counts it, such as a direct chat whose counterpart is unresolved.
 */
internal fun List<ChatListItem>.heldRowCountIsLowerBound(
    rowsMayMissChats: Boolean,
    rule: ChatFolderRule?,
    placed: Set<String>,
    accountFacts: SmartFolderAccountFacts,
    displayTitle: (ChatListItem) -> String,
): Boolean {
    if (rowsMayMissChats) return true
    val undecided = filterNot { it.foldedId in placed }
    // An empty automatic rule is manual-only, so its unknown answers never hide a chat.
    val automatic =
        rule
            ?.smartFilter
            ?.let(SmartFolderCodec::decode)
            ?.takeIf { it.children.isNotEmpty() && SmartFolderCodec.valid(it) }
    return memberBasedFolderPending(rule, undecided) ||
        (
            automatic != null &&
                undecided.any { smartFolderMatches(automatic, it, accountFacts, displayTitle) == FolderTruth.UNKNOWN }
        )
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

/** A folder's chat count in Settings and whether it is only a lower bound. */
internal data class FolderChatCount(
    val chats: Int,
    val lowerBound: Boolean,
)

/**
 * Number of chats the folder currently holds: MarmotKit's exact count over every chat, or the held rows it matches,
 * which [lowerBound] judges over the same folder source and the chats placed in or out of the folder by hand.
 */
@Suppress("LongParameterList")
private fun folderChatCount(
    folder: ChatFolder,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    mutedIds: Set<String>,
    accountFacts: SmartFolderAccountFacts,
    displayTitle: (ChatListItem) -> String,
    lowerBound: (rule: ChatFolderRule?, source: List<ChatListItem>, placed: Set<String>) -> Boolean,
): FolderChatCount {
    if (accountRef == null) return FolderChatCount(0, lowerBound = false)
    val native = appState.nativeFolderMembership(accountRef, folder.id)
    return native?.let { FolderChatCount(it.ids.size, lowerBound = false) } ?: run {
        val rule = appState.chatFolderPreferences.folderRule(accountRef, folder.id)
        val source = chatFolderSource(rule, appState.chatListItems, appState.archivedChatListItems)
        val included = appState.chatFolderPreferences.membershipFor(accountRef, folder.id)
        val excluded = appState.chatFolderPreferences.excludedChats(accountRef, folder.id)
        val ids =
            chatFolderChatIds(
                items = source,
                manualChatIds = included,
                excludedChatIds = excluded,
                rule = rule,
                activeAccountIdHex = appState.activeAccount?.accountIdHex,
                isMuted = { groupIdHex -> groupIdHex in mutedIds },
                displayTitle = displayTitle,
                accountFacts = accountFacts,
            )
        val count = source.count { it.group.groupIdHex.lowercase(Locale.ROOT) in ids }
        FolderChatCount(count, lowerBound(rule, source, included + excluded))
    }
}
