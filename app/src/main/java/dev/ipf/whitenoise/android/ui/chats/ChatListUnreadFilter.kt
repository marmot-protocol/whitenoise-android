package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.core.unreadMemberCandidateIds
import dev.ipf.whitenoise.android.core.unreadNeedsMembers
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.AccountWideRead
import dev.ipf.whitenoise.android.state.ChatFolderAccountState
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.offWindowChanges
import dev.ipf.whitenoise.android.state.readAccountWideForwardTargets
import dev.ipf.whitenoise.android.state.references
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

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
 * The account-wide unread snapshot prepared for [controller]'s list, shared across folder switches with per-folder
 * participant roster tracking. One instance lives as long as that controller.
 */
@Stable
internal class ChatListUnreadSnapshot(
    private val controller: ChatsController,
    folders: Map<String, ChatFolderAccountState>,
) {
    var snapshot by mutableStateOf<AccountWideForwardTargets?>(null)
        private set
    var readFailed by mutableStateOf(false)

    // A participant folder cannot place a candidate whose roster stayed unresolved, so that snapshot is never a
    // complete result, only a pending one, even after its failure is cleared.
    var missesRosters by mutableStateOf(false)
        private set
    var resolvedRosterFolderId by mutableStateOf<String?>(null)
        private set
    var retry by mutableIntStateOf(0)
    var loadedFolderState by mutableStateOf(folders)
        private set
    var loadedAccountFacts by mutableStateOf(SmartFolderAccountFacts.UNKNOWN)
        private set
    var unavailableWhileOpen by mutableStateOf(false)
    private var offWindowRevision by mutableLongStateOf(0L)

    /** Forgets the prepared result once no account can own it. */
    fun clear() {
        snapshot = null
        readFailed = false
        missesRosters = false
        resolvedRosterFolderId = null
        loadedAccountFacts = SmartFolderAccountFacts.UNKNOWN
        unavailableWhileOpen = false
    }

    /**
     * Reads a fresh snapshot whenever the list's membership, the folder store or, while [filterOpen], a chat outside
     * the loaded rows says the prepared one may be stale. Reuses a current snapshot across folder switches and search
     * close.
     */
    @Suppress("LongParameterList")
    suspend fun prepare(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        folderStore: State<Map<String, ChatFolderAccountState>>,
        filterOpen: State<Boolean>,
        selectedFolderId: State<String?>,
    ) = coroutineScope {
        launch { controller.offWindowChanges().collect { offWindowRevision += 1L } }
        var previousTrigger: UnreadSnapshotTrigger? = null
        snapshotFlow {
            val folderId = selectedFolderId.value
            val facts =
                if (folderNeedsMembersAndPendingSends(appState, folderId)) {
                    appState.smartFolderAccountFacts(appState.activeAccountRef, controller)
                } else {
                    SmartFolderAccountFacts.UNKNOWN
                }
            UnreadSnapshotTrigger(
                controller.materializedGroupsRevision,
                folderStore.value,
                offWindowRevision.takeIf { filterOpen.value },
                folderId,
                facts,
            )
        }.conflate()
            .collect { trigger ->
                val reused = tryReuseExistingSnapshot(appState, groupTitleCopy, trigger, previousTrigger)
                previousTrigger = trigger
                if (!reused) {
                    read(
                        appState,
                        groupTitleCopy,
                        trigger.folders,
                        trigger.selectedFolderId,
                        trigger.accountFacts,
                        filterOpen,
                    )
                }
            }
    }

    /** Reuses a current account-wide snapshot while closed, resolving only missing rosters for participant folders. */
    @Suppress("LongParameterList")
    private suspend fun tryReuseExistingSnapshot(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        trigger: UnreadSnapshotTrigger,
        previousTrigger: UnreadSnapshotTrigger?,
    ): Boolean {
        val existing = snapshot
        val closedReusable =
            existing != null &&
                trigger.openOffWindowRevision == null &&
                loadedFolderState == trigger.folders &&
                existing.preparesCurrentWindow
        return when {
            trigger.closesFilterAfter(previousTrigger) -> true
            !closedReusable -> false
            else ->
                reuseClosedSnapshotForFolder(
                    appState,
                    groupTitleCopy,
                    existing,
                    trigger.selectedFolderId,
                    trigger.accountFacts,
                )
        }
    }

    /** Reuses [existing] for [folderId] while closed, resolving missing rosters only for participant folders. */
    @Suppress("LongParameterList")
    private suspend fun reuseClosedSnapshotForFolder(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        existing: AccountWideForwardTargets,
        folderId: String?,
        accountFacts: SmartFolderAccountFacts,
    ): Boolean {
        val needsMembers = folderNeedsMembers(appState, folderId)
        return when {
            readFailed && !missesRosters -> false
            !needsMembers -> {
                missesRosters = false
                readFailed = false
                resolvedRosterFolderId = null
                loadedAccountFacts = accountFacts
                true
            }
            !readFailed &&
                !missesRosters &&
                resolvedRosterFolderId == folderId &&
                loadedAccountFacts == accountFacts -> true
            else -> {
                val timing = UnreadSnapshotPreparationTiming(filterOpen = false)
                val unresolved =
                    resolveFolderRosters(appState, groupTitleCopy, existing, folderId, accountFacts, timing)
                if (!existing.isCurrent) {
                    false
                } else {
                    resolvedRosterFolderId = folderId.takeIf { unresolved.isEmpty() }
                    loadedAccountFacts = accountFacts
                    missesRosters = unresolved.isNotEmpty()
                    readFailed = unresolved.isNotEmpty()
                    unavailableWhileOpen = false
                    true
                }
            }
        }
    }

    /** True when [folderId]'s active rule depends on group member rosters. */
    private fun folderNeedsMembers(
        appState: WhiteNoiseAppState,
        folderId: String?,
    ): Boolean {
        val account = appState.activeAccountRef ?: return false
        val rule = folderId?.let { appState.chatFolderPreferences.folderRule(account, it) }
        return rule.unreadNeedsMembers()
    }

    /** True when [folderId] combines participant filtering with pending sends, so candidate rosters depend on facts. */
    private fun folderNeedsMembersAndPendingSends(
        appState: WhiteNoiseAppState,
        folderId: String?,
    ): Boolean {
        val account = appState.activeAccountRef ?: return false
        val rule = folderId?.let { appState.chatFolderPreferences.folderRule(account, it) } ?: return false
        if (!rule.unreadNeedsMembers()) return false
        return rule.smartFilter
            ?.let { SmartFolderCodec.decode(it)?.takeIf(SmartFolderCodec::valid) }
            ?.references(FolderField.PENDING_SEND) == true
    }

    /** Resolves missing member rosters for unread candidates in [folderId] on [target]. */
    @Suppress("LongParameterList")
    private suspend fun resolveFolderRosters(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        target: AccountWideForwardTargets,
        folderId: String?,
        accountFacts: SmartFolderAccountFacts,
        timing: UnreadSnapshotPreparationTiming,
    ): Set<String> {
        val account = appState.activeAccountRef ?: return emptySet()
        val rule = folderId?.let { appState.chatFolderPreferences.folderRule(account, it) }
        if (folderId == null || !rule.unreadNeedsMembers()) return emptySet()
        val preferences = appState.chatFolderPreferences
        val rows = target.chatListItems(controller.items + controller.archivedItems)
        val ids =
            rule.unreadMemberCandidateIds(
                rows,
                preferences.membershipFor(account, folderId),
                preferences.excludedChats(account, folderId),
                controller.boundAccountIdHex(),
                accountFacts,
            ) { chatListItemDisplayTitle(it, appState, groupTitleCopy) }
        return target.resolveChatListMembers(ids).also { timing.rostersFinished(ids.size) }
    }

    /** Loads a fresh account-wide unread snapshot and resolves any required participant-folder rosters. */
    @Suppress("LongParameterList")
    private suspend fun read(
        appState: WhiteNoiseAppState,
        groupTitleCopy: GroupTitleCopy,
        folders: Map<String, ChatFolderAccountState>,
        folderId: String?,
        accountFacts: SmartFolderAccountFacts,
        filterOpen: State<Boolean>,
    ) {
        readFailed = false
        val timing = UnreadSnapshotPreparationTiming(filterOpen = filterOpen.value)
        when (val read = controller.readAccountWideForwardTargets()) {
            is AccountWideRead.Loaded -> {
                timing.readFinished()
                // Only participant folders need rosters, so others skip projecting every row here.
                val unresolved =
                    resolveFolderRosters(appState, groupTitleCopy, read.snapshot, folderId, accountFacts, timing)
                if (read.snapshot.isCurrent) {
                    snapshot = read.snapshot
                    loadedFolderState = folders
                    loadedAccountFacts = accountFacts
                    resolvedRosterFolderId =
                        folderId.takeIf { unresolved.isEmpty() && folderNeedsMembers(appState, it) }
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
        remember(controller) {
            ChatListUnreadSnapshot(controller, folderStoreState)
        }
    val unreadOnly = unreadOnlyFilter ?: localUnreadOnly
    val setUnreadOnly: (Boolean) -> Unit = { enabled ->
        // Opening always starts a fresh read, which retries a failure from while the filter was closed, so
        // that failure never reaches the first frame (#3586).
        if (enabled && !unreadOnly) unread.readFailed = false
        if (onUnreadOnlyFilterChange != null) onUnreadOnlyFilterChange(enabled) else localUnreadOnly = enabled
    }
    val currentUnreadOnly = rememberUpdatedState(unreadOnly)
    val currentSelectedFolderId = rememberUpdatedState(selectedFolderId)
    val unreadAccountReady =
        appState.activeAccountRef != null && !appState.signOutInProgress && !appState.wipeInProgress
    // Search replaces the list and resets the filter, so it pauses preparation. It keeps a prepared result,
    // which the snapshot's own currency and membership checks still govern, so closing search reopens the
    // filter on its first frame.
    val unreadPrepared = unreadOnly || (!searchOpen && unreadAccountReady)
    LaunchedEffect(controller, unreadPrepared, unreadAccountReady, unread.retry) {
        if (!unreadPrepared) {
            if (!unreadAccountReady) unread.clear()
            return@LaunchedEffect
        }
        unread.prepare(appState, groupTitleCopy, folderStoreStateSource, currentUnreadOnly, currentSelectedFolderId)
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
        selectedFolderId = selectedFolderId,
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
    selectedFolderId: String?,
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
    val needsMembers =
        selectedFolderId != null &&
            appState.activeAccountRef
                ?.let { appState.chatFolderPreferences.folderRule(it, selectedFolderId) }
                .unreadNeedsMembers()
    val rostersReady = !needsMembers || (!unread.missesRosters && unread.resolvedRosterFolderId == selectedFolderId)
    val completeUnreadSnapshot =
        displayUnreadSnapshot?.takeIf { it.coversCurrentMembership && rostersReady }
    val projected = remember(unread, appState.activeAccountRef, appState.runtimeGeneration) { UnreadProjectedWindows() }
    val filtered =
        remember(
            projected,
            unreadOnly,
            displayUnreadSnapshot,
            controller.items,
            controller.archivedItems,
            unreadRevision,
            controller.materializedGroupsRevision,
        ) {
            if (unreadOnly) {
                displayUnreadSnapshot
                    ?.chatListItems(controller.items + controller.archivedItems) { item ->
                        controller.boundAccountRef?.let { account ->
                            appState.draftStore.draftedAtSecondsFor(account, item.group.groupIdHex)
                        }
                    }?.let(projected::split)
            } else {
                null
            }
        }
    SideEffect { projected.shown = filtered }
    return ChatListUnreadFilter(
        unreadOnly = unreadOnly,
        setUnreadOnly = setUnreadOnly,
        completeSnapshot = completeUnreadSnapshot,
        activeItems = filtered?.first ?: controller.items,
        archivedItems = filtered?.second ?: controller.archivedItems,
        snapshot = unread,
    )
}

/** Remembers each published Unread window separately so an update to one cannot invalidate a count for the other. */
private class UnreadProjectedWindows {
    var shown: Pair<List<ChatListItem>, List<ChatListItem>>? = null

    fun split(items: List<ChatListItem>): Pair<List<ChatListItem>, List<ChatListItem>> {
        val active = UnreadProjectedWindow(shown?.first)
        val archived = UnreadProjectedWindow(shown?.second)
        for (item in items) {
            (if (item.group.archived) archived else active).append(item)
        }
        return active.finish() to archived.finish()
    }
}

/** Shares the previous list when projecting the same rows, checking as we partition the sorted chats. */
private class UnreadProjectedWindow(
    private val previous: List<ChatListItem>?,
) {
    private val rows = mutableListOf<ChatListItem>()
    private var unchanged = previous != null

    fun append(item: ChatListItem) {
        unchanged = unchanged && previous?.getOrNull(rows.size) == item
        rows += item
    }

    fun finish(): List<ChatListItem> = previous?.takeIf { unchanged && it.size == rows.size } ?: rows
}

/** Explicit filter dismissal restores the head; normal live pin changes retain their existing policy. */
@Composable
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
