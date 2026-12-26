package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.NativeFolderMembership
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.heldRowsPartial
import dev.ipf.whitenoise.android.state.loadedRowFolderIds
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.references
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
 * Recomputed when the folders, the held rows or the native memberships change.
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
    val pendingFolderIds =
        remember(accountFolders, folderStoreState, accountRef, controller.items, controller.archivedItems) {
            accountFolders
                .mapNotNullTo(mutableSetOf()) { folder ->
                    if (accountRef == null) return@mapNotNullTo null
                    val rule = appState.chatFolderPreferences.folderRule(accountRef, folder.id)
                    val source = chatFolderSource(rule, controller.items, controller.archivedItems)
                    folder.id.takeIf { memberBasedFolderPending(rule, source) }
                }
        }
    val smartFolderFacts = appState.smartFolderAccountFacts(accountRef)
    val heldRowsPartial = controller.heldRowsPartial()
    val partialFolderIds =
        remember(folderStoreState, accountRef, heldRowsPartial, smartFolderFacts) {
            if (accountRef == null || !heldRowsPartial) {
                emptySet()
            } else {
                appState.chatFolderPreferences.loadedRowFolderIds(accountRef, smartFolderFacts)
            }
        }
    return remember(
        accountFolders,
        controller.items,
        controller.archivedItems,
        folderContext.resolveChatIds,
        pendingFolderIds,
        selectedFolderId,
        appState.chatFolderMembership?.folders,
        partialFolderIds,
    ) {
        chatFolderChipModels(
            folders = accountFolders,
            activeItems = controller.items,
            archivedItems = controller.archivedItems,
            activeAccountIdHex = appState.activeAccount?.accountIdHex,
            ruleOf = { folderId -> accountRef?.let { appState.chatFolderPreferences.folderRule(it, folderId) } },
            membershipOf = folderContext.resolveChatIds,
            excludedOf = { id -> accountRef?.let { appState.chatFolderPreferences.excludedChats(it, id) }.orEmpty() },
            pendingFolderIds = pendingFolderIds,
            selectedFolderId = selectedFolderId,
            nativeOf = { id -> accountRef?.let { appState.nativeFolderMembership(it, id) } },
            partialFolderIds = partialFolderIds,
        )
    }
}

/**
 * Derives the visible chip row from the folder store: the user's configured
 * order, hiding empty folders unless their settings opt in to keeping them visible.
 * The selected folder stays represented while empty so its filter remains
 * visible and explicit, and so does each of [partialFolderIds], whose loaded
 * rows may be missing the chats it holds. Membership, source list, and the unread badge all
 * come from each folder's own rule (via [membershipOf], which must evaluate
 * against the matching source), so an edited default behaves exactly like a
 * custom folder.
 */
internal fun chatFolderChipModels(
    folders: List<ChatFolder>,
    activeItems: List<ChatListItem>,
    archivedItems: List<ChatListItem>,
    activeAccountIdHex: String?,
    ruleOf: (folderId: String) -> ChatFolderRule?,
    membershipOf: (folderId: String) -> Set<String>,
    pendingFolderIds: Set<String> = emptySet(),
    selectedFolderId: String? = null,
    excludedOf: (String) -> Set<String> = { emptySet() },
    nativeOf: (folderId: String) -> NativeFolderMembership? = { null },
    partialFolderIds: Set<String> = emptySet(),
): List<ChatFolderChipModel> =
    folders
        .sortedBy { it.order }
        .mapNotNull { folder ->
            // MarmotKit counts every chat in the folder, including those beyond the loaded rows.
            val (memberCount, unreadCount) =
                nativeOf(folder.id)?.let { it.ids.size to it.unreadCount }
                    ?: loadedFolderCounts(
                        chatFolderSource(ruleOf(folder.id), activeItems, archivedItems),
                        membershipOf(folder.id),
                        activeAccountIdHex,
                    )
            val pending = folder.id in pendingFolderIds
            // Loaded rows that may be missing chats cannot prove a loaded-row folder empty (#6387).
            val hiddenWhenEmpty = memberCount == 0 && !folder.showWhenEmpty && folder.id !in partialFolderIds
            if (hiddenWhenEmpty && folder.id != selectedFolderId && !pending) {
                null
            } else {
                ChatFolderChipModel(
                    folderId = folder.id,
                    systemKind = folder.systemKind,
                    customLabel = folder.name,
                    trailingCount = unreadCount,
                    pending = pending,
                    unfilteredHome =
                        folder.systemKind == SystemFolderKind.CHATS &&
                            ruleOf(folder.id) == ChatFolderRule(includeAll = true, includeMuted = true) &&
                            folder.sort == dev.ipf.whitenoise.android.state.ChatFolderSort.RECENT &&
                            excludedOf(folder.id).isEmpty(),
                    unfilteredScope =
                        folder.systemKind == SystemFolderKind.CHATS &&
                            ruleOf(folder.id) == ChatFolderRule(includeAll = true, includeMuted = true) &&
                            excludedOf(folder.id).isEmpty(),
                )
            }
        }

/**
 * A folder's member and unread counts over loaded rows, in one pass: the chip needs only "does anything match" and
 * the matched unread count, so neither the intermediate member list nor a per-row lowercase id copy is needed.
 */
private fun loadedFolderCounts(
    source: List<ChatListItem>,
    ids: Set<String>,
    activeAccountIdHex: String?,
): Pair<Int, Int> {
    var memberCount = 0
    var unreadCount = 0
    source.forEach { item ->
        if (item.foldedId in ids) {
            memberCount++
            if (item.effectiveHasUnread(activeAccountIdHex)) unreadCount++
        }
    }
    return memberCount to unreadCount
}

/** An unresolved roster is not an authoritative empty member-rule answer. */
internal fun memberBasedFolderPending(
    rule: ChatFolderRule?,
    items: Iterable<ChatListItem>,
): Boolean {
    val participants =
        if (rule?.smartFilter != null) {
            SmartFolderCodec
                .decode(rule.smartFilter)
                ?.takeIf(SmartFolderCodec::valid)
                ?.references(FolderField.PARTICIPANTS) == true
        } else {
            rule?.includeMemberPubkeys?.isNotEmpty() == true
        }
    return participants && items.any { it.memberSnapshot == null }
}
