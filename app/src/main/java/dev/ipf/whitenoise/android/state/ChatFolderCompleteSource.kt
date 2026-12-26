package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts

/**
 * Whether [accountRef]'s [folderId] folder must read every chat rather than the bounded recent windows. A sort other
 * than Recent orders every chat it holds. A folder MarmotKit cannot query natively — it tests people or an advanced
 * title, or exceeds the query limits — can only filter the rows the app holds, and the bounded windows hold at most
 * 200 of them and move on only from a visible row, so its older chats would never load (#6387). MarmotKit's own
 * people query (marmot-protocol/mdk#2983) removes the need for People folders.
 *
 * A folder that waits only for pending sends to hydrate is judged as hydrated, so selecting it does not switch the
 * list's source twice while an account binds.
 */
internal fun ChatFolderPreferences.folderNeedsCompleteChatList(
    accountRef: String,
    folderId: String,
    accountFacts: SmartFolderAccountFacts = SmartFolderAccountFacts.UNKNOWN,
): Boolean {
    val folder = foldersFor(accountRef).firstOrNull { it.id == folderId } ?: return false
    return folder.sort != ChatFolderSort.RECENT || readsLoadedRows(accountRef, folderId, accountFacts)
}

/**
 * [accountRef]'s folders that can only filter the rows the app holds, because MarmotKit has no native query for them:
 * their loaded-row matches are every match only while [ChatsController.heldRowsPartial] is false. A folder that waits
 * only for pending sends to hydrate is not one of them.
 */
internal fun ChatFolderPreferences.loadedRowFolderIds(
    accountRef: String,
    accountFacts: SmartFolderAccountFacts,
): Set<String> =
    foldersFor(accountRef).mapNotNullTo(HashSet()) { folder ->
        folder.id.takeIf { readsLoadedRows(accountRef, folder.id, accountFacts) }
    }

/** Whether [folderId] has no native query once pending sends are hydrated, so only held rows can be filtered. */
private fun ChatFolderPreferences.readsLoadedRows(
    accountRef: String,
    folderId: String,
    accountFacts: SmartFolderAccountFacts,
): Boolean {
    val facts = accountFacts.takeIf { it.pendingSendGroupIds != null } ?: SmartFolderAccountFacts.of(emptyList())
    return folderQuery(accountRef, folderId, facts) == null
}

/**
 * Whether the rows this controller last presented may be missing chats: a window of the set they came from stopped
 * short of either end when they were staged. Read from [ChatsController.presentedChatListFrame], snapshot state
 * published with the rows, so a reader recomposes when other rows reach the list, a window installed after them cannot
 * vouch for them, and a loaded-row folder keeps waiting through a source switch until the complete list's rows are
 * shown. Nothing is partial before the first presentation, when the list shows its own startup loading state.
 */
internal fun ChatsController.heldRowsPartial(): Boolean = presentedChatListFrame?.rowsPartial == true

/**
 * Whether the held rows may still be missing chats, counting the time before the first presentation as missing them.
 * Settings → Chat folders reads this, since it can open before the chat list's first rows, when its counts would
 * otherwise read as exact zeros. Chats reads [heldRowsPartial], since its startup shows its own loading state.
 */
internal fun ChatsController.heldRowsMayMissChats(): Boolean = presentedChatListFrame?.rowsPartial != false

/** The mark for rows staged from [windows] at [revision], recording whether those windows stop short of an end. */
internal fun stagedChatListFrameMark(
    windows: ChatListWindowSet,
    revision: Long,
): ChatListFrameMark {
    val partial =
        CHAT_LIST_WINDOW_VIEWS
            .mapNotNull { view -> windows.installed(view) }
            .any { snapshot -> snapshot.hasMoreBefore || snapshot.hasMoreAfter }
    return ChatListFrameMark(windows, revision, rowsPartial = partial)
}
