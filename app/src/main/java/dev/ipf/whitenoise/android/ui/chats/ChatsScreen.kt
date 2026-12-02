package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.canonicalChatListGroupId
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.core.localeInvariantFold
import dev.ipf.whitenoise.android.core.projectChatListSearchSections
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.activeAccountMessageCount
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.folderQuery
import dev.ipf.whitenoise.android.state.hasEarlierChats
import dev.ipf.whitenoise.android.state.hasFolderWindows
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.recordProductObservation
import dev.ipf.whitenoise.android.state.returnChatListToTop
import dev.ipf.whitenoise.android.ui.account.RetainedAccountAvatarPixels
import dev.ipf.whitenoise.android.ui.chats.newchat.LocalNewMessageFocusSearch
import dev.ipf.whitenoise.android.ui.chats.newchat.NewChatFlowHost
import dev.ipf.whitenoise.android.ui.common.ErrorContent
import dev.ipf.whitenoise.android.ui.common.InlineErrorBanner
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import dev.ipf.whitenoise.android.ui.common.LoadingScreen
import dev.ipf.whitenoise.android.ui.common.RetainedGroupAvatarPreparation
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.TopNoticeSlot
import dev.ipf.whitenoise.android.ui.common.loadFailurePlacement
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.rememberScrollEdgeFadeMotion
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.PlaybackTransportBar
import dev.ipf.whitenoise.android.ui.navigation.FloatingControlVisibility
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteBodyMotion
import dev.ipf.whitenoise.android.ui.settings.ChatFolderEditScreen
import dev.ipf.whitenoise.android.ui.settings.ChatFoldersScreen
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold as Scaffold

/** Keeps TTS transport and account notices visible above every chat-list state. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatListBodyFrame(
    ttsTransport: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    notice: @Composable () -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    Column(modifier) {
        ttsTransport()
        // Temporary banners follow the list's bars and playback strip and precede its persistent notices (#3312).
        TopNoticeSlot()
        notice()
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .conversationRouteBodyMotion(),
            content = content,
        )
    }
}

/** Renders the active account's authoritative chat-list projection and actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("ReturnCount", "FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "TooGenericExceptionCaught")
internal fun ChatsScreen(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    onOpenSettings: () -> Unit,
    // (chat, focusMessageId, justCreated): focusMessageId is non-null only when
    // the row was a message-body search hit (issue #290); the conversation then
    // scrolls to that message on open. justCreated is true only when the chat
    // was just created by the New Chat / Create Group flow (issue #321), which
    // opens it with the composer focused + keyboard up.
    onOpenGroup: (ChatListItem, String?, Boolean, visibleActiveListHead: ChatListReturnHead?) -> Unit,
    // MainShell supplies the request-owned presentation handoff for the
    // home-screen quick toggle. Isolated screens keep the legacy direct path.
    onQuickSwitchAccount: ((String) -> Unit)? = null,
    onQuickSwitchToAccount: ((String) -> Unit)? = null,
    // Head rows captured when the shell opened a conversation from this list.
    // Compared once on re-entry so a background reorder while away can snap to
    // item 0 without yanking an active on-list reader (issues #1313, #3280).
    conversationReturnHead: ChatListReturnHead? = null,
    onConversationReturnHeadHandled: () -> Unit = {},
    retainedAvatarPreparation: RetainedGroupAvatarPreparation? = null,
    retainedAccountAvatars: RetainedAccountAvatarPixels? = null,
    // Chat-list profile opens must capture the same visible filtered head used
    // by direct conversation opens so profile-sheet Message/shared-group routes
    // can arm the return snap (#1313).
    onPresentProfile: (npub: String, visibleActiveListHead: ChatListReturnHead?) -> Unit = { npub, _ ->
        appState.presentProfile(npub)
    },
    // Shell-owned global search state survives conversation navigation (#1941).
    globalSearchState: GlobalSearchState = GlobalSearchState(),
    onGlobalSearchStateChange: ((GlobalSearchState) -> GlobalSearchState) -> Unit = {},
    isSearchOpen: () -> Boolean = { globalSearchState.isOpen },
    searchViewport: GlobalSearchViewport? = null,
    searchRecents: GlobalSearchRecents? = null,
    // Shell-owned so the filter survives conversation navigation (issue #1897).
    selectedFolderId: String? = null,
    onSelectFolder: (String?) -> Unit = {},
    // Optional shell ownership preserves the view choice across conversation navigation.
    unreadOnlyFilter: Boolean? = null,
    onUnreadOnlyFilterChange: ((Boolean) -> Unit)? = null,
    onTtsTransportBodyClick: (() -> Unit)? = null,
    showPlaybackTransport: Boolean = true,
    onGroupCreateSubmitted: () -> Long = { 0L },
    onGroupCreateCompletedOpen: (ChatListItem, Long, flowOriginHead: ChatListReturnHead?) -> Unit = {
        item,
        _,
        flowOriginHead,
        ->
        onOpenGroup(item, null, false, flowOriginHead)
    },
    onGroupCreateFlowSuperseded: () -> Unit = {},
    diagnosticsPrompt: @Composable () -> Unit = {},
    onWelcome: ((WelcomeAction) -> Unit)? = null,
    onSavePrivateKey: (() -> Unit)? = null,
    chatsActive: () -> Boolean = { true },
    onFlipToShowQr: (() -> Unit)? = null, // #4413: opt-in forward flip opens the active profile QR.
) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        appState.recordProductObservation(dev.ipf.whitenoise.android.state.ProductObservation.INBOX)
    }
    val groupTitleCopy = rememberGroupTitleCopy()
    var showNewChatFlow by rememberSaveable { mutableStateOf(false) }
    val accountSheets = remember(appState.runtimeGeneration) { ChatListAccountSheets() }
    // The list head when New Message opened, the row its keyed scroll anchor holds while the
    // flow replaces it. Not saved: after process death the open falls back to the current head.
    val newChatFlowOriginHeadState =
        rememberNewChatFlowOriginHead(appState.activeAccountRef, appState.runtimeGeneration)
    val actionSheetChatIdState =
        remember(appState.activeAccountRef, appState.runtimeGeneration) { mutableStateOf<String?>(null) }
    var actionSheetChatId by actionSheetChatIdState
    val actionMenuOwner =
        remember(appState.activeAccountRef, appState.runtimeGeneration, selectedFolderId) { ChatContextMenuOwner() }
    DisposableEffect(actionMenuOwner) {
        onDispose { actionMenuOwner.dispose() }
    }
    // Folder-assignment sheet targets for the current selection, and the
    // create form pre-populated with them when New folder is picked there.
    val folderHandoff = rememberFolderHandoff(appState.activeAccountRef)
    val folderManagerAccount = appState.activeAccountRef
    val folderManagerRuntime = appState.runtimeGeneration
    var folderManagerOpen by remember(folderManagerAccount, folderManagerRuntime) { mutableStateOf(false) }
    LaunchedEffect(appState.signOutInProgress, appState.wipeInProgress) {
        if (appState.signOutInProgress || appState.wipeInProgress) folderManagerOpen = false
    }
    val selectedChatIds = remember { mutableStateSetOf<String>() }
    // #2925: a Select all bound to MDK's complete view; null for loaded-window selections.
    val completeSelectionState =
        remember(appState.activeAccountRef, appState.runtimeGeneration) {
            mutableStateOf<ChatListCompleteSelection?>(null)
        }
    var completeSelection by completeSelectionState
    val pendingLeaveAndDeleteState =
        remember(appState.activeAccountRef, appState.runtimeGeneration) { mutableStateOf<PendingChatDeparture?>(null) }
    var pendingLeaveAndDelete by pendingLeaveAndDeleteState
    val leavingAndDeleting =
        remember(appState.activeAccountRef, appState.runtimeGeneration) { mutableStateSetOf<String>() }
    val pendingAbandonmentState =
        remember(appState.activeAccountRef, appState.runtimeGeneration) {
            mutableStateOf<PendingChatAbandonment?>(null)
        }
    var pendingAbandonment by pendingAbandonmentState
    val resources = LocalResources.current
    val batchScope = remember(controller, appState.activeAccountRef, appState.runtimeGeneration) { AtomicBoolean(true) }
    DisposableEffect(batchScope) { onDispose { batchScope.set(false) } }
    // A confirmed explicit pin returns this list to its top once the pinned row is projected (#3555).
    val pinFollow = remember(batchScope) { ChatPinFollowOwner() }
    val stateBatch =
        remember(batchScope) {
            ChatListStateBatch(controller, batchScope, pinFollow, selectedChatIds, completeSelectionState)
        }
    stateBatch.BatchEffect(appState, resources)
    val selectionMode = selectedChatIds.isNotEmpty()
    val searchOpen = globalSearchState.isOpen
    val searchQuery = globalSearchState.query
    val globalSearchPresentationState =
        reconcileGlobalSearchFilterSheet(
            searchState = globalSearchState,
            selectionMode = selectionMode,
        )
    // Async message-body results retain their exact query/account/list key.
    // A superseding key therefore hides stale matches synchronously, before
    // the replacement effect gets its first post-composition frame (#2202).
    val folderStoreStateSource = appState.chatFolderPreferences.state.collectAsState()
    val folderStoreState by folderStoreStateSource
    val unreadFilter =
        rememberChatListUnreadFilter(
            appState = appState,
            controller = controller,
            selectedFolderId = selectedFolderId,
            searchOpen = searchOpen,
            folderStoreStateSource = folderStoreStateSource,
            groupTitleCopy = groupTitleCopy,
            unreadOnlyFilter = unreadOnlyFilter,
            onUnreadOnlyFilterChange = onUnreadOnlyFilterChange,
        )
    val unreadOnly = unreadFilter.unreadOnly
    val setUnreadOnly = unreadFilter.setUnreadOnly
    val completeUnreadSnapshot = unreadFilter.completeSnapshot
    val folderActiveItems = unreadFilter.activeItems
    val folderArchivedItems = unreadFilter.archivedItems
    val searchFolderContext =
        rememberSearchFolderContext(
            appState,
            controller,
            groupTitleCopy,
            accountRef = appState.activeAccountRef,
            activeItems = folderActiveItems,
            archivedItems = folderArchivedItems,
        )
    val accountFolders = searchFolderContext.folders
    val selectedFolder = accountFolders.firstOrNull { it.id == selectedFolderId }
    val selectedFolderRule =
        remember(folderStoreState, appState.activeAccountRef, selectedFolder) {
            selectedFolder?.let { folder ->
                appState.activeAccountRef?.let { appState.chatFolderPreferences.folderRule(it, folder.id) }
            }
        }
    // Effective folder membership: manual members plus rule matches,
    // re-derived from the live list so rule-driven chats join and leave
    // folders as rosters, unread state, and mute state change.
    val resolveFolderChatIds = searchFolderContext.resolveChatIds
    val selectedFolderChatIds =
        remember(selectedFolder, resolveFolderChatIds) { selectedFolder?.let { resolveFolderChatIds(it.id) } }
    // An archived-only folder is a view switch as well as a filter: it swaps
    // the source list to archived chats (replacing the old Archived chip).
    val advancedFolder = selectedFolderRule?.smartFilter != null
    val showArchived = !advancedFolder && selectedFolderRule?.archivedOnly == true
    val unreadFolderSelected = unreadOnly || (!advancedFolder && selectedFolderRule?.unreadOnly == true)
    // Archived matches MDK's ARCHIVED view only while its rule, members and exclusions are untouched.
    val untouchedArchivedFolder =
        remember(folderStoreState, appState.activeAccountRef, selectedFolder, selectedFolderRule) {
            val account = appState.activeAccountRef
            val folder = selectedFolder
            account != null &&
                folder?.systemKind == SystemFolderKind.ARCHIVED &&
                selectedFolderRule == ChatFolderPreferences.defaultRuleFor(SystemFolderKind.ARCHIVED) &&
                appState.chatFolderPreferences.membershipFor(account, folder.id).isEmpty() &&
                appState.chatFolderPreferences.excludedChats(account, folder.id).isEmpty()
        }
    val selectedFolderQuery =
        remember(folderStoreState, appState.activeAccountRef, selectedFolder) {
            val account = appState.activeAccountRef
            val folder = selectedFolder
            val preferences = appState.chatFolderPreferences
            folder?.let { account?.let { owner -> preferences.folderQuery(owner, it.id) } }
        }
    val completeSelectAllScope =
        chatListCompleteSelectAllScope(
            folderSelected = selectedFolder != null,
            untouchedArchivedFolder = untouchedArchivedFolder,
            unreadOnly = unreadOnly,
            searchOpen = searchOpen,
            // A folder whose own windows are not open shows only its loaded matches, so it selects only those too.
            folderQuery = selectedFolderQuery?.takeIf { it.wholeView || controller.hasFolderWindows() },
        )
    // A scope change ends any complete selection; pending reads see the cleared holder and are discarded.
    LaunchedEffect(completeSelectAllScope) { completeSelection = null }
    // A confirmation still holding the previous account's or list variant's rows must not survive
    // into the next one, where those rows are not even addressable.
    val pendingBulkDeleteState =
        remember(appState.activeAccountRef, appState.runtimeGeneration, showArchived) {
            mutableStateOf<PendingLocalChatDelete?>(null)
        }
    var pendingBulkDelete by pendingBulkDeleteState
    val searchFocusRequester = rememberGlobalSearchShortcut(searchOpen, selectionMode, onGlobalSearchStateChange)
    val scope = rememberCoroutineScope()

    /** Preserves the legacy direct-switch behavior for isolated screen owners. */
    fun switchAccountDirectly(label: String) {
        scope.launch { appState.setActiveAccount(label) }
    }
    val switchAccount: (String) -> Unit = onQuickSwitchAccount ?: ::switchAccountDirectly
    val context = LocalContext.current

    fun clearSelection() {
        completeSelection = null
        selectedChatIds.clear()
    }

    LaunchedEffect(searchOpen) {
        if (searchOpen) {
            // LaunchedEffect runs after composition + layout, so the
            // TextField node is already attached by the time we call
            // requestFocus — no explicit frame deferral needed.
            searchFocusRequester.requestFocus()
        }
    }
    LaunchedEffect(selectionMode, globalSearchState.filterSheetOpen) {
        if (globalSearchPresentationState != globalSearchState) {
            onGlobalSearchStateChange { currentState ->
                reconcileGlobalSearchFilterSheet(
                    searchState = currentState,
                    selectionMode = selectionMode,
                )
            }
        }
    }
    // Back from chat-list search unwinds search state — dismiss the filter sheet,
    // then close search (which resets query/filters per close rule) — instead of
    // exiting the app (#121, #149, #320). Selection mode takes priority (#1169).
    BackHandler(
        enabled =
            chatListBackHandlerEnabled(
                selectionMode,
                searchOpen,
                globalSearchPresentationState.filterSheetOpen,
                selectedFolderId != null,
            ),
    ) {
        when (chatListBackDismissal(selectionMode, globalSearchPresentationState, selectedFolderId != null)) {
            ChatListBackDismissal.ClearSelection -> clearSelection()
            ChatListBackDismissal.DismissFilterSheet ->
                onGlobalSearchStateChange(GlobalSearchTransitions::dismissFilterSheet)
            ChatListBackDismissal.CloseSearch ->
                onGlobalSearchStateChange(GlobalSearchTransitions::closeSearch)
            ChatListBackDismissal.ClearFolder -> onSelectFolder(null)
            null -> Unit
        }
    }

    val voiceSearchLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val recognized = globalSearchVoiceTranscript(result)
            if (recognized != null) {
                onGlobalSearchStateChange { state ->
                    GlobalSearchTransitions.setQuery(state, recognized)
                }
            }
        }

    // Advanced folders combine loaded windows; legacy folders retain their archive-side selection.
    val sourceList =
        remember(folderActiveItems, folderArchivedItems, selectedFolderRule) {
            chatFolderSource(selectedFolderRule, folderActiveItems, folderArchivedItems)
        }
    LaunchedEffect(controller, controller.recoveryProjectionGeneration, sourceList) {
        val generation = controller.recoveryProjectionGeneration
        if (generation > 0L) {
            withFrameNanos { }
            appState.recoveryDiagnostics.recordFirstVisibleFrame(generation)
        }
    }
    val loadFailurePlacement = loadFailurePlacement(controller.error != null, sourceList.isNotEmpty())
    // Prototype search filters. Folders and chat types scope the chat list before
    // the query runs, named chats narrow it further, and senders / date / content
    // constrain the per-chat message search while hiding plain chat rows.
    val searchFolderChatIds =
        remember(globalSearchState.folderFilters, resolveFolderChatIds) {
            globalSearchState.folderFilters
                .takeIf { it.isNotEmpty() }
                ?.flatMapTo(mutableSetOf()) { resolveFolderChatIds(it) }
        }
    val effectiveFolderChatIds =
        remember(selectedFolderChatIds, searchFolderChatIds) {
            intersectChatScopes(selectedFolderChatIds, searchFolderChatIds)
        }
    val folderTypeScopedList =
        remember(sourceList, globalSearchState.chatTypeFilters, effectiveFolderChatIds) {
            restrictToChatIds(
                applyGlobalSearchChatScope(sourceList, globalSearchState.chatTypeFilters, emptySet()),
                effectiveFolderChatIds,
            )
        }
    val scopedSourceList =
        remember(sourceList, globalSearchState.chatTypeFilters, globalSearchState.chatFilters, effectiveFolderChatIds) {
            globalSearchScopedChats(
                sourceList,
                globalSearchState,
                effectiveFolderChatIds,
            )
        }
    val messageSearchConstraints =
        remember(
            globalSearchState.senderFilters,
            globalSearchState.dateFilterSelection,
            globalSearchState.contentFilterSelection,
        ) {
            messageSearchConstraintsFor(globalSearchState)
        }
    val globalSearchFolderOptions = accountFolders.map { GlobalSearchFolderOption(it.id, chatFolderDisplayName(it)) }
    val globalSearchFolderNames =
        remember(globalSearchFolderOptions) { globalSearchFolderOptions.associate { it.id to it.name } }
    val selfLabel = stringResource(R.string.you)
    val globalSearchFilterOptions =
        rememberGlobalSearchFilterOptions(
            appState = appState,
            scope =
                GlobalSearchFilterScope(
                    folders = globalSearchFolderOptions,
                    chatChoices = folderTypeScopedList,
                    senderChats = scopedSourceList,
                    titleCopy = groupTitleCopy,
                    selfId = controller.boundAccountIdHex(),
                    selfLabel = selfLabel,
                    accountRef = controller.boundAccountRef,
                    accountScope = globalSearchState.accountScopeToken,
                ),
            enabled = globalSearchState.isOpen,
        )
    GlobalSearchOptionEffects(
        controller = controller,
        isOpen = globalSearchState.isOpen,
        scopedSourceList = scopedSourceList,
        options = globalSearchFilterOptions,
        onGlobalSearchStateChange = onGlobalSearchStateChange,
    )
    // Message results (#1944): any text query, or a sender / date / content filter, lists every matching
    // message from MDK's account-wide search, page by page. Chat-name and metadata matches stay above them
    // as chat rows. Attachment-only content filters switch to the Files & media library instead, and a
    // pasted npub or NIP-05 address keeps its identifier result.
    val trimmedQuery = searchQuery.trim()
    val normalizedSearchQuery = remember(trimmedQuery) { localeInvariantFold(trimmedQuery) }
    val filtersActive = searchOpen && globalSearchState.hasActiveFilters
    val searchActive = trimmedQuery.isNotEmpty() || filtersActive
    // Files-and-media browsing replaces the result list while a mode chip narrows the
    // search to attachments. It pages MDK's account attachment index (#2000): one bounded
    // native session per query, never a per-chat timeline walk.
    val browsingAttachments = searchOpen && globalSearchState.isBrowsingAttachments()
    // Titles derived inside `remember` key on the profile revision; the plain list skips it, as rows track their own.
    val titlesDerived = searchActive || browsingAttachments || selectedFolder?.sort == ChatFolderSort.NAME
    val profileRev: Any = if (titlesDerived) appState.profileRevisionForCompose else Unit
    val libraryKinds = globalSearchState.contentFilterSelection.selectedKinds
    val libraryChatScoped =
        globalSearchState.folderFilters.isNotEmpty() ||
            globalSearchState.chatTypeFilters.isNotEmpty() ||
            globalSearchState.chatFilters.isNotEmpty()
    // Search covers every chat of the account, not just the retained Home window (#3720).
    val completeScopeState =
        rememberGlobalSearchCompleteScope(
            appState = appState,
            controller = controller,
            titleCopy = groupTitleCopy,
            enabled = searchOpen && searchActive,
            seed = completeUnreadSnapshot,
            homeFolderId = selectedFolder?.id,
            folderFilters = globalSearchState.folderFilters,
            folderStore = folderStoreState,
            // A changed query or filter waits for a proven scope; the same one keeps its last scope meanwhile.
            queryKey = globalSearchState.copy(query = trimmedQuery, openFilterCategory = null),
        )
    val completeScope = completeScopeState.scope
    val scopedChatIds =
        remember(completeScope, libraryChatScoped, globalSearchState) {
            completeScope?.takeIf { libraryChatScoped }?.scopedChatIds(globalSearchState)
        }
    // A chat-scoped search never runs on a window-only or empty scope while the complete one resolves.
    val scopeUnresolved = searchOpen && searchActive && libraryChatScoped && completeScope == null
    // A scope that failed to resolve shows the existing error state with Retry rather than loading forever.
    val scopeFailed = scopeUnresolved && completeScopeState.failed
    val scopePending = scopeUnresolved && !scopeFailed
    val libraryQuery =
        remember(libraryChatScoped, scopedChatIds, messageSearchConstraints, libraryKinds, trimmedQuery) {
            globalAttachmentLibraryQuery(
                scopedChatIds = scopedChatIds,
                constraints = messageSearchConstraints,
                kinds = libraryKinds,
                rawQuery = trimmedQuery,
            )
        }
    val messageResultsMode =
        globalSearchShowsMessageResults(
            searchActive = searchActive,
            browsingAttachments = browsingAttachments,
            query = trimmedQuery,
            messageFiltersActive = messageSearchConstraints != null,
        )
    val messageResultsQuery =
        remember(trimmedQuery, messageSearchConstraints, scopedChatIds) {
            globalSearchResultsQuery(
                rawQuery = trimmedQuery,
                constraints = messageSearchConstraints,
                scopedChatIds = scopedChatIds,
            )
        }
    val messageResults =
        rememberGlobalSearchResults(
            appState,
            controller.boundAccountRef,
            messageResultsQuery,
            messageResultsMode,
            searchViewport?.messageResults,
            paused = scopeUnresolved,
        )
    val messageResultsState =
        if (scopeFailed) {
            GlobalSearchResultsState(generation = 0, batches = 1, failed = true)
        } else {
            messageResults?.shownState(messageResultsQuery)
        }
    // Pending until the session adopts this query, and on a return to a held session (#1945) until its first
    // recheck lands, so a restored deep viewport never measures a shorter list and no row unverified since the
    // reader came back is shown. An older query's rows stay listed only while just the typed text changed.
    // A failed recheck stays pending too, so a restored deep anchor keeps its guard until Retry succeeds.
    val messageResultsPending =
        messageResultsMode &&
            (scopePending || messageResultsState == null || messageResults?.recheckFailed == true)
    val messageResultChats =
        rememberSearchChats(
            controller,
            remember(messageResultsState?.results) {
                messageResultsState?.results.orEmpty().mapTo(HashSet()) { it.groupIdHex }
            },
        )
    val libraryAccount = controller.boundAccountRef
    val libraryPager =
        rememberGlobalAttachmentPager(
            appState,
            libraryAccount,
            libraryQuery,
            browsingAttachments && !scopeUnresolved,
            searchViewport?.libraryExtent,
        )
    // A returning session holds its rows back until it has reread as far as before, so the grid keeps its place.
    val libraryEntries =
        libraryPager
            ?.state
            ?.takeUnless { it.resuming }
            ?.entries
            .orEmpty()
    val libraryChats = rememberLibraryChats(controller, libraryEntries)
    val libraryTitles =
        remember(libraryChats, groupTitleCopy, profileRev) {
            libraryChats.associate { item ->
                val title = chatListItemDisplayTitle(item, appState, groupTitleCopy)
                item.group.groupIdHex.lowercase() to title
            }
        }
    val libraryItems =
        remember(libraryEntries, libraryTitles) {
            val fallback = groupTitleCopy.unavailableConversationTitle
            libraryEntries.mapNotNull { entry -> entry.toLibraryItem { libraryTitles[it.lowercase()] ?: fallback } }
        }
    val libraryLoading =
        browsingAttachments &&
            !scopeFailed &&
            (scopePending || (!libraryQuery.matchesNothing && libraryPager?.state?.loading != false))
    val libraryContent =
        GlobalAttachmentLibraryContent(
            libraryItems,
            libraryKinds,
            libraryLoading,
            libraryPager,
            scopeFailed = browsingAttachments && scopeFailed,
            onRetryScope = completeScopeState.retry,
        )
    val identifierResolution by rememberChatListIdentifierResolution(trimmedQuery, appState)
    // The quick switcher can retain this frame across an account flip, so the viewport is keyed to
    // the account, runtime and list that produced it. Within one account the owner is unchanged,
    // so opening a conversation and coming back still restores where the reader was.
    val viewportOwner =
        ChatListViewportOwner(
            accountRef = appState.activeAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            showArchived = showArchived,
        )
    val chatListState = searchViewport?.listState(showArchived) ?: key(viewportOwner) { rememberChatAvatarListState() }
    val avatarVisibleKeys = rememberChatAvatarVisibleKeys(chatListState)
    // Active/archived viewports keep separate scrolling; only decorative fades share the account lifetime.
    val edgeFadeMotion = rememberScrollEdgeFadeMotion(appState.activeAccountRef to appState.runtimeGeneration)
    val folderArrival =
        rememberChatFolderArrival(appState.activeAccountRef to appState.runtimeGeneration, selectedFolderId)
    val userGestureGeneration = rememberChatListUserGestureGeneration(chatListState)
    actionMenuOwner.AnchorViewportEffect(chatListState, actionSheetChatIdState)
    val programmaticViewportGenerationState = remember(chatListState) { mutableLongStateOf(0L) }
    var programmaticViewportGeneration by programmaticViewportGenerationState
    val viewportGeneration = userGestureGeneration + programmaticViewportGeneration
    val completeSearchSections =
        rememberCompleteChatSearchSections(
            appState = appState,
            scope = completeScope,
            state = globalSearchState,
            rawQuery = trimmedQuery,
            normalizedQuery = normalizedSearchQuery,
            titleCopy = groupTitleCopy,
            profileRevision = profileRev,
            messageOnly = messageSearchConstraints != null,
            searchActive = searchActive,
        )
    val windowSearchSections =
        // Keyed on the normalized query: whitespace and case-only edits change
        // nothing the filter can see, so they must not re-run the O(n) pass.
        remember(
            scopedSourceList,
            normalizedSearchQuery,
            effectiveFolderChatIds,
            groupTitleCopy,
            profileRev,
            messageSearchConstraints,
        ) {
            val attempt =
                if (searchActive && completeScope == null) {
                    appState.beginHostPerformance(HostPerformanceOperationFfi.CONVERSATION_SEARCH)
                } else {
                    null
                }
            try {
                projectChatListSearchSections(
                    source = scopedSourceList,
                    rawQuery = trimmedQuery,
                    appState = appState,
                    titleCopy = groupTitleCopy,
                    folderChatIds = effectiveFolderChatIds,
                    messageOnly = messageSearchConstraints != null,
                ).also { attempt?.success() }
            } catch (throwable: Throwable) {
                attempt?.failure()
                throw throwable
            }
        }
    val searchSections = completeSearchSections ?: windowSearchSections
    val visibleItems =
        remember(
            searchSections,
            selectedFolder,
            searchActive,
            unreadOnly,
            appState.activeAccountRef,
            profileRev,
        ) {
            val rows =
                searchSections.orderedItems().let { rows ->
                    if (unreadOnly) {
                        rows.filter { it.effectiveHasUnread(appState.activeAccount?.accountIdHex) }
                    } else {
                        rows
                    }
                }
            if (searchActive) rows else sortChatListFolderRows(rows, selectedFolder?.sort, appState, groupTitleCopy)
        }
    RecordUnreadFilterFirstResultFrame(
        active = unreadOnly,
        complete = completeUnreadSnapshot != null,
        rowCount = visibleItems.size,
    )

    fun visibleRowId(item: ChatListItem): String =
        if (searchActive) {
            canonicalChatListGroupId(item.id)
        } else {
            item.id
        }

    val visibleChatIds =
        remember(visibleItems, searchActive) {
            visibleItems.mapTo(mutableSetOf(), ::visibleRowId)
        }
    val orderedVisibleChatIds =
        remember(visibleItems, searchActive) {
            visibleItems.map(::visibleRowId)
        }
    val historyNotices = rememberAccountHistoryNotices(appState)
    val showChatListNotices = !searchActive && !browsingAttachments
    val leadingChatListItemCount =
        if (controller.error != null && loadFailurePlacement == LoadFailurePlacement.Inline) 1 else 0
    val visiblePinnedOrder =
        remember(visibleItems, searchActive) {
            if (searchActive) emptyList() else visibleItems.filter { it.pinned() }.map { it.id }
        }
    val pinnedBoundary =
        remember(visibleItems, showArchived, searchActive) {
            if (searchActive) {
                null
            } else {
                pinnedBoundaryIndex(
                    pinnedStates = visibleItems.map(ChatListItem::pinned),
                    showArchived = showArchived,
                )
            }
        }
    val ordinaryActiveList =
        !advancedFolder &&
            !showArchived &&
            !searchActive &&
            (selectedFolder?.sort ?: dev.ipf.whitenoise.android.state.ChatFolderSort.RECENT) ==
            dev.ipf.whitenoise.android.state.ChatFolderSort.RECENT
    val pendingHeadDemotionState =
        remember(
            controller,
            appState.activeAccountRef,
            appState.runtimeGeneration,
            showArchived,
            selectedFolderId,
            trimmedQuery,
            searchOpen,
            unreadOnly,
        ) {
            mutableStateOf<ChatListHeadDemotion?>(null)
        }
    var pendingHeadDemotion by pendingHeadDemotionState
    val pendingHeadDemotionTarget =
        pendingHeadDemotion?.viewportAnchor?.let { anchor ->
            visibleItems.firstOrNull { it.id == anchor.chatId }
        }
    val pendingHeadDemotionSettled =
        pendingHeadDemotion != null &&
            visibleItems.none { it.id == pendingHeadDemotion?.chatId && it.pinned() }
    val pendingHeadDemotionTargetIndex =
        pendingHeadDemotionTarget
            ?.let { visibleItems.indexOf(it) }
            ?.let { rowIndex ->
                chatListHeadDemotionTargetIndex(
                    rowIndex = rowIndex,
                    pinnedBoundaryIndex = pinnedBoundary,
                    leadingItemCount = leadingChatListItemCount,
                )
            }

    val chatNavigation =
        rememberChatListNavigation(
            visibleItems = visibleItems,
            showArchived = showArchived,
            advancedFolder = advancedFolder,
            appState = appState,
            onOpenGroup = onOpenGroup,
        )
    val newChatFlowHead =
        rememberChatListNewChatFlowHead(newChatFlowOriginHeadState, visibleItems, showArchived, advancedFolder)

    /** Remembers a chat or profile opened from global search for the blank search page (#4004). */
    fun recordSearchOpen(entry: GlobalSearchRecent) {
        searchRecents?.record(globalSearchState.accountScopeToken, entry)
    }

    /** Presents a profile from the visible list, remembering the list head for the return scroll. */
    fun presentProfileFromVisibleList(npub: String) {
        val visibleHead =
            if (showArchived || advancedFolder) null else chatListReturnHead(visibleItems)
        onPresentProfile(npub, visibleHead)
    }

    // Capture the visible list before the new chat appears (#3529).
    var newChatFlowLaunch by remember(appState.activeAccountRef, appState.runtimeGeneration) {
        mutableStateOf<NewMessageFlowLaunch?>(null)
    }
    val openNewMessageFlow = {
        newChatFlowHead.captureNewChatFlowOriginHead()
        showNewChatFlow = true
    }

    stateBatch.SelectionRevalidationEffect(visibleChatIds, selectionMode)
    LaunchedEffect(visibleChatIds, actionSheetChatId) {
        if (actionSheetChatId != null && actionSheetChatId !in visibleChatIds) actionSheetChatId = null
    }
    val selectedVisibleItems =
        remember(visibleItems, searchActive, selectedChatIds.size) {
            visibleItems.filter { visibleRowId(it) in selectedChatIds }
        }
    val resolvedCompleteSelection = completeSelection?.takeIf { it.resolved }
    val selectionResolving = completeSelection?.resolved == false
    // Destructive and per-row flows need loaded rows; they stay hidden while unloaded chats are selected.
    val selectionBeyondLoaded = resolvedCompleteSelection != null && selectedVisibleItems.size < selectedChatIds.size
    val selectionActions =
        remember(
            selectedVisibleItems,
            selectedChatIds.size,
            appState.activeAccount?.accountIdHex,
            resolvedCompleteSelection,
        ) {
            val loaded = chatListSelectionActions(selectedVisibleItems, appState.activeAccount?.accountIdHex)
            resolvedCompleteSelection?.let { complete ->
                chatListCompleteSelectionActions(
                    loaded,
                    complete,
                    allLoaded = selectedVisibleItems.size == selectedChatIds.size,
                )
            } ?: loaded
        }
    val bulkArchiveAction = selectionActions.archiveAction
    val pinnedOrderedIds = remember(controller.items) { chatListPinnedOrder(controller.items) }

    fun pinnedIndex(item: ChatListItem): Int? = chatListPinnedIndex(pinnedOrderedIds, item)

    val actionScope =
        remember(
            controller,
            appState.activeAccountRef,
            appState.runtimeGeneration,
            selectedFolderId,
            showArchived,
            searchOpen,
            trimmedQuery,
            unreadOnly,
        ) { AtomicBoolean(true) }
    DisposableEffect(actionScope) {
        onDispose { actionScope.set(false) }
    }

    val chatListActions =
        rememberChatListActions(
            appState = appState,
            controller = controller,
            actionScope = actionScope,
            batchScope = batchScope,
            pinFollow = pinFollow,
            folderHandoff = folderHandoff,
            pendingHeadDemotion = pendingHeadDemotionState,
            inputs =
                ChatListActions.Inputs(
                    context = context,
                    resources = resources,
                    ordinaryActiveList = ordinaryActiveList,
                    visibleItems = visibleItems,
                    visibleChatIds = visibleChatIds,
                    chatListState = chatListState,
                    viewportGeneration = viewportGeneration,
                    pinnedIndex = ::pinnedIndex,
                    clearSelection = ::clearSelection,
                ),
        )

    // Hoisted list state so the jump-to-top FAB (issue #413) can both read the
    // scroll position for its visibility predicate and drive the animated
    // scroll-to-top on tap. Archived/active sources own separate state. Folder
    // and search datasets retain this state so LazyColumn can preserve a valid
    // keyed anchor and animate shared rows without an unsolicited scroll.
    val chatListDatasetKey =
        ChatListDatasetKey(
            showArchived = showArchived,
            folderId = selectedFolderId,
            query = normalizedSearchQuery,
            accountRef = appState.activeAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            searchFilters = globalSearchState.viewportFilters(),
        )
    // Capture restoration before the reset effect records a fresh dataset. Only an existing deep
    // viewport needs the complete body list to avoid clamping its retained message anchor.
    val preservePendingSearchAnchor =
        rememberSearchBodyAnchorRestoration(
            datasetKey = chatListDatasetKey,
            sameDataset = searchViewport?.resetState(showArchived)?.appliedDatasetKey == chatListDatasetKey,
            listState = chatListState,
            loading = messageResultsPending,
        )
    ChatListSearchTopResetEffect(
        listState = chatListState,
        datasetKey = chatListDatasetKey,
        searchActive = searchActive,
        viewportState = searchViewport?.resetState(showArchived),
        onScrollRequested = {
            searchViewport?.selection?.selected = GlobalSearchSelectedResult()
            programmaticViewportGeneration += 1L
        },
    )
    ChatListUnreadTopResetEffect(
        listState = chatListState,
        datasetKey = chatListDatasetKey,
        unreadOnly = unreadOnly,
        searchOpen = searchOpen,
        onScrollRequested = { programmaticViewportGeneration += 1L },
    )
    GlobalSearchGridResetEffect(searchViewport, chatListDatasetKey, browsingAttachments)
    var headScrollCorrectionInProgress by remember(chatListDatasetKey) { mutableStateOf(false) }
    val chatDragSelection =
        rememberChatListDragSelection(
            accountRef = appState.activeAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            selectedChatIds = selectedChatIds,
            completeSelection = completeSelectionState,
        )
    // Row drag callbacks and drag effects keep their composition's values; remembered so unchanged ones keep identity.
    val chatDragInputs =
        remember(chatListState, visibleChatIds, orderedVisibleChatIds) {
            ChatListDragSelection.Inputs(chatListState, visibleChatIds, orderedVisibleChatIds)
        }

    LaunchedEffect(appState.activeAccountRef, appState.runtimeGeneration) {
        chatDragSelection.finishChatDrag(clearSelection = true)
        actionSheetChatId = null
    }
    chatDragSelection.chatDragSelectionEffects(
        datasetKey = chatListDatasetKey,
        inputs = chatDragInputs,
        programmaticViewportGenerationState = programmaticViewportGenerationState,
    )
    val chatListWindowView = if (showArchived) ChatListViewFfi.ARCHIVED else ChatListViewFfi.CHATS
    LaunchedEffect(
        controller,
        appState.activeAccountRef,
        appState.runtimeGeneration,
        selectedFolderId,
        advancedFolder,
    ) {
        if (advancedFolder) controller.returnSmartFolderWindowsToTop()
    }
    val hasEarlierChats = !unreadOnly && !advancedFolder && controller.hasEarlierChats(chatListWindowView)
    val jumpToTopVisible by
        rememberChatListJumpToTopVisible(
            chatListState = chatListState,
            controller = controller,
            viewportOwner = viewportOwner,
            chatListWindowView = chatListWindowView,
            hasEarlierChats = hasEarlierChats,
        )
    chatListBackwardPagingEffect(
        chatListState = chatListState,
        controller = controller,
        chatListWindowView = chatListWindowView,
        hasEarlierChats = hasEarlierChats,
        searchActive = searchActive,
    )
    chatListForwardPagingEffects(
        chatListState = chatListState,
        controller = controller,
        chatListWindowView = chatListWindowView,
        selectedFolderId = selectedFolderId,
        advancedFolder = advancedFolder,
        unreadOnly = unreadOnly,
        visibleItems = visibleItems,
        visibleChatIds = visibleChatIds,
        searchActive = searchActive,
    )
    val resumeBaseline = rememberChatListResumeBaseline()
    // Keep a new chat-list head flush at the top when live activity reorders keyed items (issues #541 / #1313 /
    // #1651). LazyColumn otherwise pins the previous head by key, leaving the promoted row above or clipped by the
    // viewport. Two paths, both via [ChatListHeadSnap] (background returns: ChatListResumeBaseline):
    //   - Return from a conversation: if the head changed while the list was off-screen, snap regardless of the
    //     restored scroll index (#1313).
    //   - Active on-list reader: animate the one-row correction only from the true top so both keyed rows move
    //     together; never yank a deeper reader or interrupt active scrolling (#541 / #1651).
    // Keyed on `showArchived` so the tracked head resets alongside `chatListState` on a view swap.
    val activeHeadId = visibleItems.firstOrNull()?.id.takeIf { ordinaryActiveList }
    val activeReturnHead = chatListReturnHead(visibleItems).takeIf { ordinaryActiveList }
    chatListState.conversationReturnHeadSnapEffect(
        conversationReturnHead = conversationReturnHead,
        activeReturnHead = activeReturnHead,
        ordinaryActiveList = ordinaryActiveList,
        programmaticViewportGeneration = programmaticViewportGenerationState,
        onConversationReturnHeadHandled = onConversationReturnHeadHandled,
    )
    ChatListActiveHeadScrollEffect(
        listState = chatListState,
        activeHeadId = activeHeadId,
        pinnedOrder = visiblePinnedOrder,
        datasetKey = chatListDatasetKey,
        isActiveList = ordinaryActiveList,
        userHeadDemotion = pendingHeadDemotion,
        userHeadDemotionSettled = pendingHeadDemotionSettled,
        userHeadDemotionTargetIndex = pendingHeadDemotionTargetIndex,
        viewportGeneration = viewportGeneration,
        userGestureGeneration = userGestureGeneration,
        onUserHeadDemotionConsumed = { consumed ->
            if (pendingHeadDemotion == consumed) pendingHeadDemotion = null
        },
        onHeadReorderInProgressChange = { inProgress ->
            if (inProgress && !headScrollCorrectionInProgress) programmaticViewportGeneration += 1L
            headScrollCorrectionInProgress = inProgress
        },
        resumeBaseline = resumeBaseline,
    )
    val headReorderInProgress =
        rememberChatListHeadReorderGate(
            activeHeadId = activeHeadId,
            datasetKey = chatListDatasetKey,
            isActiveList = ordinaryActiveList,
            scrollCorrectionInProgress = headScrollCorrectionInProgress,
            resumeBaseline = resumeBaseline,
        )
    SideEffect { pinFollow.currentScope = ChatPinFollowScope(chatListDatasetKey, userGestureGeneration) }
    val unpinnedVisibleIds =
        remember(visibleItems) {
            visibleItems.filterNot { it.pinned() }.mapTo(mutableSetOf()) { chatPinFollowId(it.id) }
        }
    ChatPinFollowToTopEffect(
        listState = chatListState,
        request = pinFollow.request,
        datasetKey = chatListDatasetKey,
        userGestureGeneration = userGestureGeneration,
        unpinnedVisibleIds = unpinnedVisibleIds,
        motionSettled = !headScrollCorrectionInProgress && !headReorderInProgress && pendingHeadDemotion == null,
        hasEarlierRows = { !unreadOnly && !advancedFolder && controller.hasEarlierChats(chatListWindowView) },
        returnWindowToTop = {
            controller.returnChatListToTopFrame(chatListWindowView)?.let { installed ->
                object : ChatPinFollowHeadPresented {
                    override fun presented() = controller.chatListFramePresented(installed)

                    override fun superseded() = controller.chatListFrameSuperseded(installed)
                }
            }
        },
        onScrollStarted = { programmaticViewportGeneration += 1L },
        onConsumed = pinFollow::consume,
    )
    val headPromotionMotionEligible by
        remember(chatListState, ordinaryActiveList) {
            derivedStateOf {
                ordinaryActiveList &&
                    chatListState.firstVisibleItemIndex == 0 &&
                    !chatListState.isScrollInProgress
            }
        }
    val rowPlacementDurationMillis =
        rememberChatListRowPlacementDurationMillis(
            orderedRowIds = if (searchActive) emptyList() else orderedVisibleChatIds,
            pinnedBoundaryIndex = pinnedBoundary.takeUnless { searchActive },
            datasetKey = chatListDatasetKey,
            headPromotionEligible = headPromotionMotionEligible,
            resumeBaseline = resumeBaseline,
        )
    val rowPlacementInProgress =
        rememberChatListRowPlacementGate(
            orderedRowIds = if (searchActive) emptyList() else orderedVisibleChatIds,
            pinnedBoundaryIndex = pinnedBoundary.takeUnless { searchActive },
            leadingItemCount = leadingChatListItemCount.takeUnless { searchActive } ?: 0,
            placementDurationMillis = rowPlacementDurationMillis,
            resumeEpoch = resumeBaseline.epoch,
        )
    val chatListInteractionsEnabled = !headReorderInProgress && !rowPlacementInProgress
    val archivedUnreadCount =
        remember(controller.archivedItems) {
            controller.archivedItems.count { it.hasUnread }
        }
    val activeUnreadCount =
        remember(controller.items) {
            controller.items.count { it.hasUnread }
        }
    val pendingFolderIds =
        remember(
            accountFolders,
            folderStoreState,
            appState.activeAccountRef,
            controller.items,
            controller.archivedItems,
            controller.memberSnapshotsRevision,
        ) {
            accountFolders
                .mapNotNullTo(mutableSetOf()) { folder ->
                    val accountRef = appState.activeAccountRef ?: return@mapNotNullTo null
                    val rule = appState.chatFolderPreferences.folderRule(accountRef, folder.id)
                    val source = chatFolderSource(rule, controller.items, controller.archivedItems)
                    folder.id.takeIf { memberBasedFolderPending(rule, source) }
                }
        }
    val folderChipModels =
        remember(
            accountFolders,
            controller.items,
            controller.archivedItems,
            resolveFolderChatIds,
            pendingFolderIds,
            selectedFolderId,
            appState.chatFolderMembership?.folders,
        ) {
            chatFolderChipModels(
                folders = accountFolders,
                activeItems = controller.items,
                archivedItems = controller.archivedItems,
                activeAccountIdHex = appState.activeAccount?.accountIdHex,
                ruleOf = { folderId ->
                    appState.activeAccountRef?.let { appState.chatFolderPreferences.folderRule(it, folderId) }
                },
                membershipOf = resolveFolderChatIds,
                excludedOf = { id ->
                    appState.activeAccountRef
                        ?.let {
                            appState.chatFolderPreferences.excludedChats(it, id)
                        }.orEmpty()
                },
                pendingFolderIds = pendingFolderIds,
                selectedFolderId = selectedFolderId,
                nativeOf = { id -> appState.activeAccountRef?.let { appState.nativeFolderMembership(it, id) } },
            )
        }
    // An empty selected folder remains visible and active until the user picks
    // another chip. Clear only when the configured folder itself is deleted.
    LaunchedEffect(accountFolders, selectedFolderId) {
        if (selectedFolderId != null && accountFolders.none { it.id == selectedFolderId }) {
            onSelectFolder(null)
        }
    }

    if (showNewChatFlow) {
        CompositionLocalProvider(
            LocalShellPlaybackHost provides LocalShellPlaybackHost.current.takeIf { showPlaybackTransport },
            LocalNewMessageFocusSearch provides newChatFlowLaunch?.searchFocus,
        ) {
            dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog(
                origin = newChatFlowLaunch?.origin,
                penMotion = newChatFlowLaunch?.pen,
                ownerKey = appState.activeAccountRef to appState.runtimeGeneration,
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
                onDismissRequest = {
                    showNewChatFlow = false
                    newChatFlowLaunch = null
                    onGroupCreateFlowSuperseded()
                },
            ) {
                NewChatFlowHost(
                    appState = appState,
                    onOpenConversation = { item, justCreated ->
                        showNewChatFlow = false
                        newChatFlowLaunch = null
                        onOpenGroup(item, null, justCreated, newChatFlowHead.newChatFlowReturnHead())
                    },
                    onClose = dismiss,
                    onGroupCreateSubmitted = onGroupCreateSubmitted,
                    onGroupCreateCompletedOpen = { item, requestToken ->
                        showNewChatFlow = false
                        newChatFlowLaunch = null
                        onGroupCreateCompletedOpen(item, requestToken, newChatFlowHead.newChatFlowReturnHead())
                    },
                )
            }
        }
    }

    // Folder editor handoff: create-from-selection (folderId = null) or
    // long-press edit on a chip (folderId set). Same in-place swap as the
    // new-chat flow so filter/search/list state survives close/save.
    val folderManagerAvailable = folderManagerAccount != null && !appState.signOutInProgress && !appState.wipeInProgress
    if (folderManagerOpen && folderManagerAvailable) {
        dev.ipf.whitenoise.android.ui.conversation.PlaybackFlowContent(
            enabled = showPlaybackTransport,
            onSourceLeave = { folderManagerOpen = false },
        ) {
            ChatFoldersScreen(appState, onBack = { folderManagerOpen = false })
        }
        return
    }
    val folderEditorTargets = folderHandoff.editorChatIds
    val folderEditorAccountRef = appState.activeAccountRef
    val folderEditId = folderHandoff.editingFolderId
    if (folderEditorAccountRef != null && (folderEditorTargets != null || folderEditId != null)) {
        dev.ipf.whitenoise.android.ui.conversation.PlaybackFlowContent(
            enabled = showPlaybackTransport,
            onSourceLeave = {
                folderHandoff.editorChatIds = null
                folderHandoff.editingFolderId = null
            },
        ) {
            ChatFolderEditScreen(
                appState = appState,
                accountRef = folderEditorAccountRef,
                folderId = folderEditId,
                onClose = {
                    folderHandoff.editorChatIds = null
                    folderHandoff.editingFolderId = null
                },
                initialManualChatIds = folderEditorTargets.orEmpty(),
            )
        }
        return
    }

    fun otherSheetOpen(): Boolean =
        actionSheetChatId != null ||
            folderHandoff.pickerChatIds != null ||
            pendingBulkDelete != null ||
            pendingLeaveAndDelete != null ||
            accountSheets.isOpen

    fun listUnobstructed() = !showNewChatFlow && !otherSheetOpen() && !globalSearchPresentationState.filterSheetOpen
    if (listUnobstructed()) diagnosticsPrompt() // Consent belongs to the unobstructed list after account setup.
    FlipToShowQrEffect(appState, onFlipToShowQr) {
        val noListAction = !folderManagerOpen && !folderHandoff.editorOpen && selectedChatIds.isEmpty()
        noListAction && listUnobstructed() && pendingAbandonment == null && !isSearchOpen() && chatsActive()
    }
    val returnedSearchSelection = rememberReturnedSearchSelection(searchViewport?.selection)
    globalSearchReturnFocusExpiryEffect(
        owner = searchViewport?.selection,
        ready =
            searchActive &&
                !browsingAttachments &&
                !messageResultsPending &&
                messageResultsState?.failed != true,
    ) {
        val selected = returnedSearchSelection?.takeIf { it == searchViewport?.selection?.selected }
        val result =
            messageResultsState?.results?.firstOrNull { selected?.matches(it.groupIdHex, it.messageIdHex) == true }
        !selectionMode &&
            result != null &&
            !chatListState.isScrollInProgress &&
            chatListState.layoutInfo.visibleItemsInfo.any { it.key == globalSearchResultItemKey(result) }
    }
    val openMessageResult by rememberUpdatedState<(GlobalSearchResult) -> Unit> { result ->
        searchViewport?.selection?.selected = GlobalSearchSelectedResult(result.groupIdHex, result.messageIdHex)
        chatNavigation.openSearchMessage(result.groupIdHex, result.messageIdHex, messageResultChats)
    }
    val messageResultsActions =
        remember(messageResults, scopeFailed, completeScopeState) {
            GlobalSearchResultsActions(
                onOpen = { openMessageResult(it) },
                onLoadMore = { messageResults?.loadMore() },
                onRetry = { if (scopeFailed) completeScopeState.retry() else messageResults?.retry() },
            )
        }
    val messageResultSelected =
        remember(returnedSearchSelection, searchViewport?.selection?.selected) {
            { result: GlobalSearchResult ->
                returnedSearchSelection == searchViewport?.selection?.selected &&
                    returnedSearchSelection?.matches(result.groupIdHex, result.messageIdHex) == true
            }
        }
    val messageResultsContent =
        globalSearchResultsContent(
            appState = appState,
            state = messageResultsState,
            chats = messageResultChats,
            titleCopy = groupTitleCopy,
            filterCount = if (filtersActive) GlobalSearchActiveChips.from(globalSearchState).count else 0,
            selected = messageResultSelected,
            actions = messageResultsActions,
        )

    /** One focus attempt for the result row a return from its chat lands on, never a scroll. */
    @Composable
    fun messageResultReturnFocus(result: GlobalSearchResult): Modifier =
        globalSearchReturnFocusModifier(
            restoredSelection = !selectionMode && messageResultsContent.selected(result),
            returnGeneration = searchViewport?.selection?.returnGeneration ?: 0L,
            consumeReturn = { searchViewport?.selection?.let { it.consumeReturnFocus(it.returnGeneration) } == true },
        ) {
            !chatListState.isScrollInProgress &&
                chatListState.layoutInfo.visibleItemsInfo.any { it.key == globalSearchResultItemKey(result) }
        }
    // The rows and bars read the screen's state through these holders where they use it.
    val actions =
        rememberLatestChatsScreenActions(
            object : ChatsScreenActions {
                override fun visibleRowIdOf(item: ChatListItem) = visibleRowId(item)

                override fun pinnedIndexOf(item: ChatListItem) = pinnedIndex(item)

                override fun clearChatSelection() = clearSelection()

                override fun recordOpenedSearch(entry: GlobalSearchRecent) = recordSearchOpen(entry)

                override fun presentVisibleListProfile(npub: String) = presentProfileFromVisibleList(npub)
            },
        )
    val screenInputs =
        ChatListScreenInputs(
            appState = appState,
            controller = controller,
            stateBatch = stateBatch,
            chatListActions = chatListActions,
            actionScope = actionScope,
            visibleChatIds = visibleChatIds,
            selectedFolder = selectedFolder,
            groupTitleCopy = groupTitleCopy,
        )
    val selectionInputs =
        ChatListSelectionInputs(
            selectionMode = selectionMode,
            selectedChatIds = selectedChatIds,
            completeSelection = completeSelectionState,
            leavingAndDeleting = leavingAndDeleting,
            pendingBulkDelete = pendingBulkDeleteState,
            pendingLeaveAndDelete = pendingLeaveAndDeleteState,
            pendingAbandonment = pendingAbandonmentState,
        )
    val rowInputs =
        ChatListRowInputs(
            screen = screenInputs,
            selection = selectionInputs,
            searchActive = searchActive,
            rowPlacementDurationMillis = rowPlacementDurationMillis,
            chatListInteractionsEnabled = chatListInteractionsEnabled,
            actionMenuOwner = actionMenuOwner,
            actionSheetChatId = actionSheetChatIdState,
            chatDragSelection = chatDragSelection,
            chatDragInputs = chatDragInputs,
            chatNavigation = chatNavigation,
            searchViewport = searchViewport,
        )
    val chatRowContent: @Composable LazyItemScope.(ChatListItem, Int) -> Unit =
        { item, targetIndex -> ChatListRowContent(item, targetIndex, rowInputs, actions) }

    Scaffold(
        topNoticeSlot = false,
        topBar = {
            ChatsTopBarSlot(
                ChatListTopBarInputs(
                    appState = appState,
                    controller = controller,
                    stateBatch = stateBatch,
                    selectionMode = selectionMode,
                    accountSheets = accountSheets,
                    retainedAccountAvatars = retainedAccountAvatars,
                    searchOpen = searchOpen,
                    searchQuery = searchQuery,
                    searchFocusRequester = searchFocusRequester,
                    globalSearchState = globalSearchState,
                    onGlobalSearchStateChange = onGlobalSearchStateChange,
                    switchAccount = switchAccount,
                    onQuickSwitchToAccount = onQuickSwitchToAccount,
                    voiceSearchLauncher = voiceSearchLauncher,
                    onOpenSettings = onOpenSettings,
                    selfLabel = selfLabel,
                ),
                actions,
            )
        },
        bottomBar = {
            ChatsBottomBarSlot(
                ChatListSelectionBarInputs(
                    screen = screenInputs,
                    selection = selectionInputs,
                    selectedVisibleItems = selectedVisibleItems,
                    selectionBeyondLoaded = selectionBeyondLoaded,
                    selectionResolving = selectionResolving,
                    resolvedCompleteSelection = resolvedCompleteSelection,
                    selectionActions = selectionActions,
                    bulkArchiveAction = bulkArchiveAction,
                    completeSelectAllScope = completeSelectAllScope,
                    scope = scope,
                    resources = resources,
                ),
                actions,
            )
        },
        floatingActionButton = {
            FloatingControlVisibility(
                visible = !searchOpen && !selectionMode,
                motionEnabled = rememberSystemAnimationsEnabled(),
            ) {
                ChatsNewMessageFab(
                    appState,
                    openNewMessageFlow,
                    onNewMessageOrigin = { pen ->
                        newChatFlowLaunch = pen?.let { NewMessageFlowLaunch(it.origin, it) }
                    },
                    hidePen = { showNewChatFlow && newChatFlowLaunch?.pen?.drawsSource?.invoke() == true },
                )
            }
        },
    ) { padding ->
        if (shouldPresentGlobalSearchFilterSheet(searchState = globalSearchState, selectionMode = selectionMode)) {
            GlobalSearchFilterPicker(
                state = globalSearchState,
                options = globalSearchFilterOptions,
                onStateChange = onGlobalSearchStateChange,
            )
        }
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                // The scaffold padding above already clears a side cutout or side navigation bar, so the
                // body frame's banner slot must not pad for them again (#3312).
                .consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        ) {
            // Folder chips stay available above the empty list and yield to the search bar.
            val folderAccount = appState.activeAccountRef
            if (folderAccount != null && !searchOpen) {
                key(folderAccount, appState.runtimeGeneration) {
                    val selectFolder =
                        rememberChatFolderAvatarSelection(appState, folderAccount, onSelectFolder) { id ->
                            val rule = id?.let { appState.chatFolderPreferences.folderRule(folderAccount, it) }
                            val source = chatFolderSource(rule, folderActiveItems, folderArchivedItems)
                            val candidates = restrictToChatIds(source, id?.let { resolveFolderChatIds(it) })
                            val sort = accountFolders.firstOrNull { it.id == id }?.sort
                            val archived = rule?.smartFilter == null && rule?.archivedOnly == true
                            val target =
                                if (archived == showArchived) chatListState else searchViewport?.listState(archived)
                            val ranked = sortChatListFolderRows(candidates, sort, appState, groupTitleCopy)
                            folderAvatarViewport(ranked, target)
                        }
                    ChatListFilterChips(
                        chips = folderChipModels,
                        chatsUnreadCount = appState.activeAccountMessageCount(),
                        selectedFolderId = selectedFolderId,
                        onSelect = selectFolder,
                        onEditFolder = { folderHandoff.editingFolderId = it },
                        onManageFolders = {
                            val sameOwner =
                                appState.activeAccountRef == folderManagerAccount &&
                                    appState.runtimeGeneration == folderManagerRuntime
                            val available = !appState.signOutInProgress && !appState.wipeInProgress
                            if (sameOwner && available) {
                                folderManagerOpen = true
                            }
                        },
                    )
                }
            }
            if (shouldShowGlobalSearchFilterControls(
                    searchState = globalSearchState,
                    selectionMode = selectionMode,
                )
            ) {
                GlobalSearchFilterControlsRow(
                    state = globalSearchState,
                    folderNames = globalSearchFolderNames,
                    onRemoveFilter = { chipId ->
                        onGlobalSearchStateChange { state -> GlobalSearchTransitions.removeFilter(state, chipId) }
                    },
                    onClearAll = {
                        onGlobalSearchStateChange(GlobalSearchTransitions::clearAllFilters)
                    },
                )
            }
            // Pasted-identifier resolution result (#344). Sits above the list so
            // a recognized npub / NIP-05 surfaces a tappable result while
            // plain-text queries below keep filtering the list. When the active
            // account already has a 1:1 chat with the resolved key, the result
            // IS that chat row and tapping it opens the conversation directly
            // (issue #344 step 2); otherwise it's an "open profile" affordance
            // routing into the shared profile sheet, which handles the
            // Start-chat path (step 3). Hidden for plain-text queries.
            ChatListIdentifierResult(
                resolution = identifierResolution,
                appState = appState,
                accountRef = controller.boundAccountRef,
                existingDirectChat = { npub -> appState.existingDirectChat(npub) },
                onOpenChat = { chat ->
                    recordSearchOpen(GlobalSearchRecent.Chat(chat.group.groupIdHex))
                    chatNavigation.openGroupFromVisibleList(chat, null, false)
                },
                onOpenProfile = { npub ->
                    recordSearchOpen(GlobalSearchRecent.Profile(npub))
                    presentProfileFromVisibleList(npub)
                },
            )
            GlobalSearchRecentStrip(
                recents = searchRecents,
                scopeToken = globalSearchState.accountScopeToken,
                visible = globalSearchRecentsVisible(globalSearchState) && !selectionMode,
                controller = controller,
                appState = appState,
                onOpenChat = { chat -> chatNavigation.openGroupFromVisibleList(chat, null, false) },
                onOpenProfile = ::presentProfileFromVisibleList,
            )
            ChatListBodyFrame(
                modifier = Modifier.fillMaxSize(),
                ttsTransport = {
                    if (showPlaybackTransport) {
                        PlaybackTransportBar(
                            appState = appState,
                            onBodyClick = onTtsTransportBodyClick,
                        )
                    }
                },
                notice = {
                    ChatListPersistentNotices(appState, historyNotices, showChatListNotices, sourceList, chatNavigation)
                    ChatListReminders(appState, controller, showChatListNotices, onSavePrivateKey)
                },
            ) {
                val unreadOwnerAvailable =
                    appState.activeAccountRef != null && !appState.signOutInProgress && !appState.wipeInProgress
                val unreadActionsAvailable = !searchOpen && !selectionMode && unreadOwnerAvailable
                val otherScope = searchOpen || searchActive || showArchived || unreadOnly || selectedFolderId != null
                val welcome = onWelcome.takeIf { controller.showsFirstRun(sourceList.isEmpty(), otherScope) }
                val canRunWelcome = {
                    !otherScope && chatsActive() && !showNewChatFlow && !folderManagerOpen && !otherSheetOpen()
                }
                FirstRunTapEffect(appState, onWelcome, canRunWelcome, openNewMessageFlow) { newChatFlowLaunch = it }
                key(appState.activeAccountRef, appState.runtimeGeneration, selectedFolderId, searchOpen) {
                    val listEmpty = visibleItems.isEmpty()
                    val emptyPageScroll = key(listEmpty, showArchived, unreadOnly) { rememberScrollState() }
                    val unreadRefreshPending = unreadOnly && completeUnreadSnapshot == null
                    val failedUnreadSnapshot = unreadOnly && unreadFilter.snapshot.readFailed
                    val loadingSource = controller.isLoading && sourceList.isEmpty()
                    val blockingLoad = loadFailurePlacement == LoadFailurePlacement.FullScreen
                    val activeEmptyPageScroll =
                        emptyPageScroll.takeUnless {
                            unreadRefreshPending || failedUnreadSnapshot || loadingSource || blockingLoad
                        }
                    ChatListUnreadPullSurface(
                        unreadOnly = unreadOnly,
                        actionsAvailable = unreadActionsAvailable,
                        gestureEnabled =
                            unreadActionsAvailable &&
                                appState.swipePreferences.state.pullUnread &&
                                actionSheetChatId == null &&
                                !actionMenuOwner.pointerHeld,
                        atTop = {
                            chatListState.unreadPullArmed(unreadOnly, listEmpty, hasEarlierChats, activeEmptyPageScroll)
                        },
                        onUnreadOnlyChange = { setUnreadOnly(it) },
                        status = {
                            if (!failedUnreadSnapshot && unreadRefreshPending && !listEmpty) {
                                CircularProgressIndicator(Modifier.size(16.dp).testTag("chats.unread_refresh"))
                            }
                            if (failedUnreadSnapshot && !listEmpty) {
                                TextButton(onClick = { unreadFilter.snapshot.retry++ }) {
                                    Text(stringResource(R.string.pull_unread_retry))
                                }
                            }
                        },
                    ) {
                        // Keep the list and its viewport alive across temporary unread membership changes.
                        val keepChatListMounted =
                            !browsingAttachments &&
                                (unreadOnly || visibleItems.isNotEmpty() || messageResultsMode) &&
                                !blockingLoad &&
                                !blockLocalSearchRows(
                                    loading = messageResultsPending,
                                    hasLocalRows = visibleItems.isNotEmpty() || messageResultsMode,
                                    preservePendingAnchor = preservePendingSearchAnchor,
                                )
                        if (keepChatListMounted) {
                            PreparedChatListAvatarContent(
                                appState,
                                visibleItems,
                                chatListState,
                                ::visibleRowId,
                                accountRef = controller.boundAccountRef,
                                surfaceIdentity = controller,
                                retainedPreparation = retainedAvatarPreparation,
                            ) {
                                LazyColumn(
                                    modifier =
                                        Modifier
                                            .fillMaxSize()
                                            .testTag("chats.list")
                                            .trackWhiteNoiseHeader(chatListState)
                                            .clipToBounds()
                                            .chatListEdgeFade(chatListState, motion = edgeFadeMotion)
                                            .then(folderArrival)
                                            .cancelPointersAcrossChatListMotion(chatListInteractionsEnabled)
                                            .onGloballyPositioned(chatDragSelection::updateListBounds),
                                    state = chatListState,
                                ) {
                                    controller.error
                                        ?.takeIf {
                                            loadFailurePlacement == LoadFailurePlacement.Inline &&
                                                visibleItems.isNotEmpty()
                                        }?.let { failure ->
                                            item(key = "chat-list-load-error") {
                                                InlineErrorBanner(
                                                    error = failure,
                                                    onRetry = controller::retryLoad,
                                                )
                                            }
                                        }
                                    if (searchActive) {
                                        if (searchSections.groups.isNotEmpty()) {
                                            item(
                                                key = CHAT_LIST_SEARCH_GROUPS_HEADER_KEY,
                                                contentType = CHAT_LIST_SEARCH_HEADER_CONTENT_TYPE,
                                            ) {
                                                SectionHeader(
                                                    text = stringResource(R.string.chat_list_filter_groups),
                                                    modifier = Modifier.testTag(CHAT_LIST_SEARCH_GROUPS_HEADER_TAG),
                                                )
                                            }
                                        }
                                        chatListRows(
                                            searchSections.groups,
                                            ::visibleRowId,
                                            avatarVisibleKeys,
                                            content = chatRowContent,
                                        )
                                        if (messageResultsMode) {
                                            globalSearchResultItems(messageResultsContent) { result ->
                                                messageResultReturnFocus(result)
                                            }
                                        }
                                    } else {
                                        chatListRowsWithPinnedBoundary(
                                            visibleItems,
                                            pinnedBoundary,
                                            rowPlacementDurationMillis,
                                            avatarVisibleKeys,
                                            chatRowContent,
                                        )
                                    }
                                }
                            }
                        }
                        when {
                            browsingAttachments ->
                                GlobalAttachmentLibraryHost(
                                    appState = appState,
                                    account = controller.boundAccountRef,
                                    chats = libraryChats,
                                    library = libraryContent,
                                    viewport = searchViewport,
                                    onOpenMessage = { group, message ->
                                        chatNavigation.openSearchMessage(group, message, libraryChats)
                                    },
                                )
                            failedUnreadSnapshot && listEmpty ->
                                Column(Modifier.fillMaxSize().padding(16.dp)) {
                                    Text(stringResource(R.string.pull_unread_load_failed))
                                    TextButton(onClick = { unreadFilter.snapshot.retry++ }) {
                                        Text(stringResource(R.string.pull_unread_retry))
                                    }
                                }
                            unreadRefreshPending && listEmpty -> LoadingScreen()
                            loadingSource -> {
                                val slowCopy = stringResource(R.string.chat_list_startup_slow)
                                LoadingScreen(message = slowCopy.takeIf { controller.startupTakingLonger })
                            }
                            blockingLoad ->
                                ErrorContent(
                                    stringResource(R.string.couldnt_load_chats),
                                    requireNotNull(controller.error),
                                    onRetry = controller::retryLoad,
                                )
                            // A failed recheck after Back keeps the deep anchor's guard and offers Retry, which
                            // returns the reader to where they were once the rows are confirmed (#1945).
                            messageResults?.recheckFailed == true && preservePendingSearchAnchor ->
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    GlobalSearchResultsFooter(messageResultsContent)
                                }
                            blockLocalSearchRows(
                                loading = messageResultsPending,
                                hasLocalRows = visibleItems.isNotEmpty() || messageResultsMode,
                                preservePendingAnchor = preservePendingSearchAnchor,
                            ) ->
                                // A restored deep anchor still waits; fresh local name matches remain usable.
                                LoadingScreen(message = stringResource(R.string.conversation_search_loading))
                            // Message results own their loading, failure, empty and end states at the list boundary.
                            messageResultsMode -> Unit
                            sourceList.isEmpty() && showArchived && !unreadOnly -> EmptyArchivedChats(emptyPageScroll)
                            sourceList.isEmpty() && !unreadOnly ->
                                EmptyChats(
                                    appState,
                                    onCreate = openNewMessageFlow,
                                    scrollState = emptyPageScroll,
                                    onWelcome = welcome?.let(accountSheets::welcomeActions),
                                    canShareInvite = canRunWelcome,
                                ) { newChatFlowLaunch = it }
                            visibleItems.isEmpty() && identifierResolution != IdentifierResolution.None ->
                                controller.error
                                    ?.takeIf { loadFailurePlacement == LoadFailurePlacement.Inline }
                                    ?.let { failure ->
                                        InlineErrorBanner(
                                            error = failure,
                                            onRetry = controller::retryLoad,
                                            modifier = Modifier.align(Alignment.TopCenter),
                                        )
                                    }
                            visibleItems.isEmpty() ->
                                Column(Modifier.fillMaxSize()) {
                                    controller.error
                                        ?.takeIf { loadFailurePlacement == LoadFailurePlacement.Inline }
                                        ?.let { failure ->
                                            InlineErrorBanner(
                                                error = failure,
                                                onRetry = controller::retryLoad,
                                            )
                                        }
                                    Box(Modifier.fillMaxWidth().weight(1f)) {
                                        ChatListNoResults(
                                            query = searchQuery.trim(),
                                            unreadFolderSelected = unreadFolderSelected,
                                            filtersActive = filtersActive,
                                            scrollState = emptyPageScroll,
                                        )
                                    }
                                }
                            else -> Unit
                        }
                        ChatListJumpToTopControl(
                            visible = { jumpToTopVisible && !selectionMode },
                            modifier = Modifier.matchParentSize(),
                            onClick = {
                                scope.launch {
                                    programmaticViewportGeneration += 1L
                                    // For a very deep scroll, animating every row to the top is a
                                    // multi-second crawl. Snap to a near-top index first, then animate
                                    // the final viewport so the motion stays short at any depth.
                                    if (chatListState.firstVisibleItemIndex > CHAT_LIST_JUMP_TO_TOP_SNAP_INDEX) {
                                        chatListState.scrollToItem(CHAT_LIST_JUMP_TO_TOP_SNAP_INDEX)
                                    }
                                    chatListState.animateScrollToItem(0)
                                    controller.returnChatListToTop(chatListWindowView)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    folderHandoff.pickerChatIds?.let { targets ->
        ChatFolderPickerSheet(
            appState = appState,
            targetChatIds = targets,
            onCreateFolder = {
                folderHandoff.pickerChatIds = null
                folderHandoff.editorChatIds = targets.toSet()
                clearSelection()
            },
            onDismiss = { folderHandoff.pickerChatIds = null },
        )
    }

    pendingAbandonment?.let { request ->
        ChatAbandonmentHost(
            request = request,
            appState = appState,
            controller = controller,
            busyChats = leavingAndDeleting,
            onDismiss = { pendingAbandonment = null },
        )
    }

    pendingLeaveAndDelete?.let { request ->
        ChatDepartureBatchDialog(
            request = request,
            appState = appState,
            controller = controller,
            actions =
                ChatDepartureActions(
                    onDismiss = { pendingLeaveAndDelete = null },
                    onAccepted = ::clearSelection,
                    canStart = { request.targets.none { it.groupId in leavingAndDeleting } },
                    onBusyChange = { busy ->
                        request.targets.forEach { target ->
                            if (busy) {
                                leavingAndDeleting.add(target.groupId)
                            } else {
                                leavingAndDeleting.remove(target.groupId)
                            }
                        }
                    },
                ),
        )
    }

    ChatListLocalDeleteConfirmation(
        appState = appState,
        controller = controller,
        pendingRequest = pendingBulkDeleteState,
        busyChats = leavingAndDeleting,
        groupTitleCopy = groupTitleCopy,
        onAccepted = ::clearSelection,
    )
}
