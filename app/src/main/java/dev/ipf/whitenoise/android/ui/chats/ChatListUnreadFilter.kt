package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.core.unreadMemberCandidateIds
import dev.ipf.whitenoise.android.core.unreadNeedsMembers
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.AccountWideRead
import dev.ipf.whitenoise.android.state.ChatFolderAccountState
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.readAccountWideForwardTargets
import kotlinx.coroutines.flow.conflate

/**
 * The unread-only filter as the chat list renders it: whether it is on, the complete snapshot that lets it show
 * off-window chats, and the active and archived rows it filters to (every row while it is off).
 */
internal class ChatListUnreadFilter(
    val unreadOnly: Boolean,
    val setUnreadOnly: (Boolean) -> Unit,
    val completeSnapshot: AccountWideForwardTargets?,
    val activeItems: List<ChatListItem>,
    val archivedItems: List<ChatListItem>,
    val snapshot: ChatListUnreadSnapshot,
)

/**
 * The account-wide unread snapshot prepared for [controller]'s list and [selectedFolderId], with the outcome of its
 * latest read. One instance lives as long as that list and folder.
 */
@Stable
internal class ChatListUnreadSnapshot(
    private val controller: ChatsController,
    private val selectedFolderId: String?,
    folders: Map<String, ChatFolderAccountState>,
) {
    var snapshot by mutableStateOf<AccountWideForwardTargets?>(null)
        private set
    var readFailed by mutableStateOf(false)

    // A participant folder cannot place a candidate whose roster stayed unresolved, so that snapshot is never a
    // complete result, only a pending one, even after its failure is cleared.
    var missesRosters by mutableStateOf(false)
        private set
    var retry by mutableIntStateOf(0)
    var loadedFolderState by mutableStateOf(folders)
        private set
    var unavailableWhileOpen by mutableStateOf(false)

    /** Forgets the prepared result once no account can own it. */
    fun clear() {
        snapshot = null
        readFailed = false
        missesRosters = false
        unavailableWhileOpen = false
    }

    /**
     * Reads a fresh snapshot whenever the list's membership, the folder store or, while [filterOpen], a row
     * revision says the prepared one may be stale. Runs until cancelled.
     */
    suspend fun prepare(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        folderStore: State<Map<String, ChatFolderAccountState>>,
        filterOpen: State<Boolean>,
    ) {
        // Folder changes, including the store's first load, request one latest follow-up without cancelling
        // the active native read. While the filter is closed, row-level revisions start none, since retained
        // rows already override the snapshot, and a membership change starts one only once the prepared result
        // stops serving it. Paging, evictions and off-window chats entering the window leave it serving.
        // Opening the filter starts one, because an off-window row can change with no event here, such as a
        // chat read on another device, and while it is open its rows' revisions, including committed commands
        // on them, keep it current. The prepared result shows at once in both cases; closing starts no read.
        var previousTrigger: UnreadSnapshotTrigger? = null
        snapshotFlow {
            UnreadSnapshotTrigger(
                controller.materializedGroupsRevision,
                folderStore.value,
                controller.forwardTargetsRevision.takeIf { filterOpen.value },
            )
        }.conflate()
            .collect { trigger ->
                val noReadNeeded =
                    trigger.closesFilterAfter(previousTrigger) ||
                        (
                            trigger.changesClosedMembershipAfter(previousTrigger) &&
                                !readFailed &&
                                loadedFolderState == trigger.folders &&
                                snapshot?.preparesCurrentWindow == true
                        )
                previousTrigger = trigger
                if (noReadNeeded) return@collect
                read(appState, groupTitleCopy, trigger.folders, filterOpen)
            }
    }

    private suspend fun read(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        folders: Map<String, ChatFolderAccountState>,
        filterOpen: State<Boolean>,
    ) {
        readFailed = false
        val timing = UnreadSnapshotPreparationTiming(filterOpen = filterOpen.value)
        when (val read = controller.readAccountWideForwardTargets()) {
            is AccountWideRead.Loaded -> {
                timing.readFinished()
                val account = appState.activeAccountRef
                val rule =
                    account?.let { owner ->
                        selectedFolderId?.let { appState.chatFolderPreferences.folderRule(owner, it) }
                    }
                // Only participant folders need rosters, so others skip projecting every row here.
                val unresolved =
                    if (account != null && selectedFolderId != null && rule.unreadNeedsMembers()) {
                        val preferences = appState.chatFolderPreferences
                        val rows = read.snapshot.chatListItems(controller.items + controller.archivedItems)
                        val ids =
                            rule.unreadMemberCandidateIds(
                                rows,
                                preferences.membershipFor(account, selectedFolderId),
                                preferences.excludedChats(account, selectedFolderId),
                                controller.boundAccountIdHex(),
                            ) { chatListItemDisplayTitle(it, appState, groupTitleCopy) }
                        read.snapshot.resolveChatListMembers(ids).also { timing.rostersFinished(ids.size) }
                    } else {
                        emptySet()
                    }
                if (read.snapshot.isCurrent) {
                    snapshot = read.snapshot
                    loadedFolderState = folders
                    readFailed = unresolved.isNotEmpty()
                    missesRosters = unresolved.isNotEmpty()
                }
                unavailableWhileOpen = !read.snapshot.isCurrent && filterOpen.value
            }
            AccountWideRead.Failed -> readFailed = true
            AccountWideRead.Unavailable -> unavailableWhileOpen = filterOpen.value
        }
    }
}

/**
 * Owns the chat list's unread-only filter. The complete native snapshot is prepared while this list is mounted,
 * so the temporary view opens ready (#3586). A non-null [unreadOnlyFilter] is hoisted by the caller, which then
 * receives changes through [onUnreadOnlyFilterChange]; otherwise the filter is local to this list and folder.
 */
@Composable
@Suppress("LongParameterList") // One parameter per input the filter reads, so a stale capture cannot hide.
internal fun rememberChatListUnreadFilter(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    selectedFolderId: String?,
    searchOpen: Boolean,
    folderStoreStateSource: State<Map<String, ChatFolderAccountState>>,
    groupTitleCopy: GroupTitleCopy,
    unreadOnlyFilter: Boolean?,
    onUnreadOnlyFilterChange: ((Boolean) -> Unit)?,
): ChatListUnreadFilter {
    val folderStoreState by folderStoreStateSource
    var localUnreadOnly by
        remember(appState.activeAccountRef, appState.runtimeGeneration, selectedFolderId, searchOpen) {
            mutableStateOf(false)
        }
    val unread =
        remember(controller, selectedFolderId) {
            ChatListUnreadSnapshot(controller, selectedFolderId, folderStoreState)
        }
    val unreadOnly = unreadOnlyFilter ?: localUnreadOnly
    val setUnreadOnly: (Boolean) -> Unit = { enabled ->
        // Opening always starts a fresh read, which retries a failure from while the filter was closed, so
        // that failure never reaches the first frame (#3586).
        if (enabled && !unreadOnly) unread.readFailed = false
        if (onUnreadOnlyFilterChange != null) onUnreadOnlyFilterChange(enabled) else localUnreadOnly = enabled
    }
    val currentUnreadOnly = rememberUpdatedState(unreadOnly)
    val unreadAccountReady =
        appState.activeAccountRef != null && !appState.signOutInProgress && !appState.wipeInProgress
    // Search replaces the list and resets the filter, so it pauses preparation. It keeps a prepared result,
    // which the snapshot's own currency and membership checks still govern, so closing search reopens the
    // filter on its first frame.
    val unreadPrepared = unreadOnly || (!searchOpen && unreadAccountReady)
    LaunchedEffect(controller, selectedFolderId, unreadPrepared, unreadAccountReady, unread.retry) {
        if (!unreadPrepared) {
            if (!unreadAccountReady) unread.clear()
            return@LaunchedEffect
        }
        unread.prepare(appState, groupTitleCopy, folderStoreStateSource, currentUnreadOnly)
    }
    // A list with no complete reader cannot honor the filter, so opening it falls back to every chat, but
    // only once a read made while it is open says so. A background read that failed or found no reader
    // before the filter opened is retried by the read that opening starts instead.
    LaunchedEffect(unreadOnly, unread.unavailableWhileOpen) {
        // An unavailable answer only applies to the opening it was read for, so a later opening waits for its own read.
        if (!unreadOnly) {
            unread.unavailableWhileOpen = false
        } else if (unread.unavailableWhileOpen) {
            setUnreadOnly(false)
        }
    }
    return rememberUnreadFilterRows(
        appState = appState,
        controller = controller,
        unreadOnly = unreadOnly,
        setUnreadOnly = setUnreadOnly,
        unread = unread,
        folderStoreState = folderStoreState,
    )
}

/** Filters the list's rows to the prepared unread snapshot while the filter is on, and every row while it is off. */
@Composable
@Suppress("LongParameterList") // One parameter per input the rows read, so a stale capture cannot hide.
private fun rememberUnreadFilterRows(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    unreadOnly: Boolean,
    setUnreadOnly: (Boolean) -> Unit,
    unread: ChatListUnreadSnapshot,
    folderStoreState: Map<String, ChatFolderAccountState>,
): ChatListUnreadFilter {
    // Only the filtered rows depend on row revisions; reading it while off would recompose ChatsScreen on every fold.
    val unreadRevision = if (unreadOnly) controller.forwardTargetsRevision else 0L
    // Retained rows override the snapshot, so row revisions, new chats and local deletions keep it complete.
    // Only a removal of unknown cause withholds its off-window rows until the next read completes it again,
    // and a participant folder's unresolved rosters keep the result pending until a read resolves them.
    val displayUnreadSnapshot =
        unread.snapshot?.takeIf { unread.loadedFolderState == folderStoreState && it.isCurrent }
    val completeUnreadSnapshot =
        displayUnreadSnapshot?.takeIf { it.coversCurrentMembership && !unread.missesRosters }
    val unreadItems =
        remember(
            unreadOnly,
            displayUnreadSnapshot,
            controller.items,
            controller.archivedItems,
            unreadRevision,
            controller.materializedGroupsRevision,
        ) {
            if (unreadOnly) {
                displayUnreadSnapshot?.chatListItems(controller.items + controller.archivedItems) { item ->
                    controller.boundAccountRef?.let { account ->
                        appState.draftStore.draftedAtSecondsFor(account, item.group.groupIdHex)
                    }
                }
            } else {
                null
            }
        }
    val folderActiveItems =
        remember(unreadItems, controller.items) {
            unreadItems?.filterNot { it.group.archived } ?: controller.items
        }
    val folderArchivedItems =
        remember(unreadItems, controller.archivedItems) {
            unreadItems?.filter { it.group.archived } ?: controller.archivedItems
        }
    return ChatListUnreadFilter(
        unreadOnly = unreadOnly,
        setUnreadOnly = setUnreadOnly,
        completeSnapshot = completeUnreadSnapshot,
        activeItems = folderActiveItems,
        archivedItems = folderArchivedItems,
        snapshot = unread,
    )
}

/** Explicit filter dismissal restores the head; normal live pin changes retain their existing policy. */
@Composable
@Suppress("FunctionNaming")
internal fun ChatListUnreadTopResetEffect(
    listState: LazyListState,
    datasetKey: ChatListDatasetKey,
    unreadOnly: Boolean,
    searchOpen: Boolean,
    onScrollRequested: () -> Unit = {},
) {
    val previous = remember(listState, datasetKey, searchOpen) { UnreadViewportState(unreadOnly) }
    SideEffect {
        if (previous.unreadOnly && !unreadOnly && !searchOpen) {
            onScrollRequested()
            listState.requestScrollToItem(0)
        }
        previous.unreadOnly = unreadOnly
    }
}

private class UnreadViewportState(
    var unreadOnly: Boolean,
)
