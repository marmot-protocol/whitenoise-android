package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.state.references
import dev.ipf.whitenoise.android.state.restoreExcludedChat
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.state.smartFolderSummary
import dev.ipf.whitenoise.android.ui.chats.chatPickerItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveConfirmation
import dev.ipf.whitenoise.android.ui.conversation.ShellRouteLeaveGuard
import java.util.Locale

internal const val CHAT_FOLDER_EDIT_CONTENT_TAG = "chat-folder-edit-content"

/**
 * Create/edit form for one chat folder: name and description, Included Chats, the automatic rules (People,
 * Keyword, category switches) and a live Preview. A new folder persists only on Save, and Back asks before
 * discarding it (M027, M028). An existing folder saves every valid edit as it happens and on leaving, so Back
 * returns directly; a blank name or invalid rule keeps the last saved value.
 */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun ChatFolderEditScreen(
    appState: WhiteNoiseAppState,
    accountRef: String,
    folderId: String?,
    onClose: () -> Unit,
    initialManualChatIds: Set<String> = emptySet(),
) {
    if (appState.signOutInProgress ||
        appState.wipeInProgress ||
        appState.activeAccountRef != accountRef
    ) {
        return
    }
    key(accountRef, folderId, appState.runtimeGeneration) {
        ChatFolderEditSession(appState, accountRef, folderId, onClose, initialManualChatIds)
    }
}

/** Draft fields and pending callbacks belong to exactly one account/folder editing session. */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
private fun ChatFolderEditSession(
    appState: WhiteNoiseAppState,
    accountRef: String,
    folderId: String?,
    onClose: () -> Unit,
    initialManualChatIds: Set<String>,
) {
    val runtimeGeneration = remember { appState.runtimeGeneration }
    var active by remember { mutableStateOf(true) }
    var submitted by remember { mutableStateOf(false) }
    LaunchedEffect(appState.activeAccountRef) {
        if (appState.activeAccountRef != accountRef) onClose()
    }

    /** True while edits still apply to the account and folder store that opened the editor. */
    fun canMutate() =
        active &&
            appState.activeAccountRef == accountRef &&
            appState.runtimeGeneration == runtimeGeneration &&
            !appState.signOutInProgress &&
            !appState.wipeInProgress
    val store = appState.chatFolderPreferences
    // Initialization/migration belongs to opening the editor, before the atomic Save boundary.
    remember(store, accountRef) { store.foldersFor(accountRef) }
    val storeState by store.state.collectAsState()
    val existing =
        remember(folderId, storeState) {
            folderId?.let { id -> store.foldersFor(accountRef).firstOrNull { it.id == id } }
        }
    val existingRule = remember(folderId) { folderId?.let { store.folderRule(accountRef, it) } }
    // An un-renamed default stores "" and renders a localized label — prefill
    // that label so editing it doesn't demand a name the user already sees.
    val prefillName = existing?.let { chatFolderDisplayName(it) }.orEmpty()
    val name = rememberTextFieldState(prefillName)
    val description = rememberTextFieldState(existing?.description.orEmpty())
    val initialSort = remember { existing?.sort ?: ChatFolderSort.RECENT }
    var sort by rememberSaveable { mutableStateOf(initialSort) }
    var includeAll by rememberSaveable { mutableStateOf(existingRule?.includeAll ?: false) }
    val initialShowWhenEmpty = remember { existing?.showWhenEmpty ?: false }
    var showWhenEmpty by rememberSaveable { mutableStateOf(initialShowWhenEmpty) }
    val keyword = rememberTextFieldState(existingRule?.keyword.orEmpty())
    // Manual folders retain the ordinary native window until advanced rules are explicitly chosen.
    val initialSmart = remember { existingRule?.smartFilter }
    var smartPayload by rememberSaveable { mutableStateOf(initialSmart) }
    val smartRoot = remember(smartPayload) { smartPayload?.let(SmartFolderCodec::decode) }

    var unreadOnly by rememberSaveable { mutableStateOf(existingRule?.unreadOnly ?: false) }
    var includeMuted by rememberSaveable { mutableStateOf(existingRule?.includeMuted ?: false) }
    var groupsOnly by rememberSaveable { mutableStateOf(existingRule?.groupsOnly ?: false) }
    var archivedOnly by rememberSaveable { mutableStateOf(existingRule?.archivedOnly ?: false) }
    var unreadMentionsOnly by rememberSaveable { mutableStateOf(existingRule?.unreadMentionsOnly ?: false) }
    var directChatsOnly by rememberSaveable { mutableStateOf(existingRule?.directChatsOnly ?: false) }
    var pinnedOnly by rememberSaveable { mutableStateOf(existingRule?.pinnedOnly ?: false) }
    val initialManual =
        remember {
            folderId?.let { store.membershipFor(accountRef, it) }
                ?: initialManualChatIds.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        }
    var manualChatIds by rememberSaveable(stateSaver = FolderSelectionSaver) { mutableStateOf(initialManual) }
    var memberHexes by rememberSaveable(stateSaver = FolderSelectionSaver) {
        mutableStateOf(existingRule?.includeMemberPubkeys ?: emptySet())
    }
    var picker by rememberSaveable { mutableStateOf<FolderPicker?>(null) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var pendingRouteExit by remember { mutableStateOf<ShellLeaveConfirmation?>(null) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var failed by rememberSaveable { mutableStateOf(false) }
    var deleteFailed by rememberSaveable { mutableStateOf(false) }

    /** The rule as the controls show it, read at call time so a same-frame edit is never missed. */
    fun currentRule() =
        ChatFolderRule(
            includeMemberPubkeys = memberHexes,
            unreadOnly = unreadOnly,
            includeMuted = includeMuted,
            keyword =
                keyword.text
                    .toString()
                    .trim()
                    .takeIf { it.isNotBlank() },
            groupsOnly = groupsOnly,
            archivedOnly = archivedOnly,
            unreadMentionsOnly = unreadMentionsOnly,
            directChatsOnly = directChatsOnly,
            pinnedOnly = pinnedOnly,
            smartFilter = smartPayload,
            includeAll = includeAll,
        )
    val rule = currentRule()
    val initialRule = (existingRule ?: ChatFolderRule()).copy(smartFilter = initialSmart)
    val smartRuleValid = smartPayloadSavable(smartPayload, initialSmart) { smartRoot }
    val missing = folderId != null && existing == null
    // Comparing quick payloads decodes both rules, so name and description keystrokes must not repeat it.
    val smartRuleUnchanged =
        remember(smartPayload, initialSmart) { sameQuickFilterPayload(smartPayload, initialSmart) }

    fun currentDraft() =
        FolderDraft(
            name.text.toString(),
            description.text.toString(),
            currentRule(),
            manualChatIds,
            showWhenEmpty,
            sort,
        )
    val draft = currentDraft()
    // What the store last accepted, built from the store rather than restored fields: opening writes nothing, and
    // an edit the store rejected before a configuration change still differs and is retried.
    var lastSaved by remember {
        mutableStateOf(
            FolderDraft(
                prefillName,
                existing?.description.orEmpty(),
                existingRule ?: ChatFolderRule(),
                initialManual,
                initialShowWhenEmpty,
                initialSort,
            ),
        )
    }
    var backRetryFailed by remember { mutableStateOf(false) }
    val awaitingDurableSave = rememberSaveable { mutableStateOf(false) }
    val dirty =
        name.text.toString() != prefillName ||
            description.text.toString() != existing?.description.orEmpty() ||
            rule.copy(smartFilter = initialSmart) != initialRule ||
            !smartRuleUnchanged ||
            manualChatIds != initialManual ||
            showWhenEmpty != initialShowWhenEmpty ||
            sort != initialSort

    /**
     * Persist an existing folder's draft. A blank name keeps the stored name and an invalid rule keeps the stored
     * rule, so leaving never loses or corrupts the last valid value; other fields still save.
     */
    fun autosave() {
        val current = currentDraft()
        if (folderId == null || current == lastSaved) return
        if (!canMutate() || submitted) return
        awaitingDurableSave.value = true
        val trimmedName = current.name.trim()
        // Check the payload being committed: an edit made just before Back or disposal has not recomposed yet.
        val savedRule = current.rule.autosavedOver(store.folderRule(accountRef, folderId))
        // An untouched prefill on an un-renamed default is not a rename: persisting it would freeze the
        // localized label into the store and the folder would stop following locale changes.
        val renamed = existing?.name.orEmpty().isNotEmpty() || trimmedName != prefillName
        val saved =
            try {
                store.commitFolderDraft(
                    accountRef = accountRef,
                    folderId = folderId,
                    name = trimmedName.takeIf { renamed && it.isNotEmpty() },
                    description = current.description.trim(),
                    manualChatIds = current.manualChatIds,
                    rule = savedRule,
                    showWhenEmpty = current.showWhenEmpty,
                    sort = current.sort,
                )
            } catch (_: Exception) {
                null
            }
        failed = saved == null
        if (saved != null) {
            lastSaved = current
            backRetryFailed = false
        }
    }
    LaunchedEffect(draft) { autosave() }
    val latestAutosave by rememberUpdatedState(::autosave)
    DisposableEffect(Unit) {
        onDispose {
            latestAutosave()
            active = false
        }
    }

    /** A failed save keeps the editor open once so the error is seen before leaving. */
    fun canLeaveExistingFolder(): Boolean {
        autosave()
        if (!failed || missing) return true
        return backRetryFailed.also { backRetryFailed = true }
    }

    /** Back leaves an existing folder after saving it, and confirms discarding a dirty new draft. */
    fun back() {
        when {
            confirmDelete -> confirmDelete = false
            folderId != null -> if (canLeaveExistingFolder()) onClose()
            dirty -> discard = true
            else -> onClose()
        }
    }

    ShellRouteLeaveGuard { confirmation ->
        if (folderId == null && dirty) {
            pendingRouteExit = confirmation
            discard = true
        } else if (folderId == null || canLeaveExistingFolder()) {
            confirmation.proceed()
        }
    }
    FolderRecoveryDurabilityGuard(
        store = store,
        accountRef = accountRef,
        folderId = folderId.takeUnless { missing },
        pendingSave = awaitingDurableSave,
        acceptedDraft = {
            autosave()
            currentDraft().takeIf { canMutate() && !submitted && it == lastSaved }
        },
        onSaveResult = { failed = !it },
    )
    BackHandler(onBack = ::back)

    /** Creates the new folder; existing folders autosave instead. */
    @Suppress("ReturnCount") // Early exits preserve route ownership and reject invalid or superseded actions.
    fun save() {
        if (folderId != null || !smartRuleValid) return
        if (!canMutate() || submitted) return
        val trimmedName =
            name.text
                .toString()
                .trim()
                .takeIf { it.isNotEmpty() } ?: return
        submitted = true
        val saved =
            try {
                store.commitFolderDraft(
                    accountRef = accountRef,
                    folderId = null,
                    name = trimmedName,
                    description = description.text.toString().trim(),
                    manualChatIds = manualChatIds,
                    rule = rule.takeIf { it != ChatFolderRule() },
                    showWhenEmpty = showWhenEmpty,
                    sort = sort,
                )
            } catch (_: Exception) {
                null
            }
        if (saved != null) {
            onClose()
        } else {
            submitted = false
            failed = true
        }
    }

    /** Delete the exact folder opened by this session without committing the draft. */
    fun delete() {
        confirmDelete = false
        if (!canMutate() || submitted || folderId == null) return
        submitted = true
        val deleted =
            try {
                store.deleteFolder(accountRef, folderId)
            } catch (_: Exception) {
                false
            }
        if (deleted) {
            onClose()
        } else {
            submitted = false
            deleteFailed = true
        }
    }

    val groupTitleCopy = rememberGroupTitleCopy()
    val activeHex = appState.activeAccount?.accountIdHex
    val source = chatFolderSource(rule, appState.chatListItems, appState.archivedChatListItems)
    val memberRows = rememberSettingsPeople(appState)
    val excludedIds = remember(folderId, storeState) { folderId?.let { store.excludedChats(accountRef, it) }.orEmpty() }
    val preview =
        rememberFolderPreviewState(
            appState = appState,
            accountRef = accountRef,
            source = source,
            manualChatIds = manualChatIds,
            excludedChatIds = excludedIds,
            rule = rule,
            activeHex = activeHex,
            profileRevision = appState.profileRevisionForCompose,
            groupTitleCopy = groupTitleCopy,
            sort = sort,
            storeState = storeState,
        )

    ChatFolderEditContent(
        state =
            ChatFolderEditFormState(
                isNew = folderId == null,
                showWhenEmpty = showWhenEmpty,
                sort = sort,
                includeAll = includeAll,
                name = name,
                description = description,
                keyword = keyword,
                unreadOnly = unreadOnly,
                includeMuted = includeMuted,
                groupsOnly = groupsOnly,
                archivedOnly = archivedOnly,
                unreadMentionsOnly = unreadMentionsOnly,
                directChatsOnly = directChatsOnly,
                pinnedOnly = pinnedOnly,
                manualChatCount = manualChatIds.size,
                excludedChatCount = excludedIds.size,
                peopleCount = memberHexes.size,
                previewCount = preview.rows.size,
                advancedRules = smartPayload != null,
                smartRoot = smartRoot,
                pendingSendsHydrated = preview.pendingSendsHydrated,
                canSave =
                    name.text.isNotBlank() &&
                        !missing &&
                        !submitted &&
                        canMutate() &&
                        smartRuleValid,
                canDelete = folderId != null && !missing && !submitted && canMutate(),
                error = folderEditError(missing, deleteFailed, failed, folderId, name.text.isBlank()),
            ),
        onShowWhenEmptyChange = { showWhenEmpty = it },
        onSortChange = { sort = it },
        onIncludeAllChange = { includeAll = it },
        onUnreadOnlyChange = { unreadOnly = it },
        onIncludeMutedChange = { includeMuted = it },
        onGroupsOnlyChange = {
            groupsOnly = it
            if (it) directChatsOnly = false
        },
        onUnreadMentionsOnlyChange = { unreadMentionsOnly = it },
        onDirectChatsOnlyChange = {
            directChatsOnly = it
            if (it) groupsOnly = false
        },
        onPinnedOnlyChange = { pinnedOnly = it },
        people = FolderPeople(memberRows, appState) { input -> appState.accountIdHex(input).takeIf { canMutate() } },
        onRulesChange = { tree -> if (canMutate()) smartPayload = SmartFolderCodec.encode(tree) },
        onArchivedOnlyChange = { archivedOnly = it },
        onOpenManualChats = { picker = FolderPicker.Chats },
        onOpenPeople = { picker = FolderPicker.People },
        onOpenPreview = { picker = FolderPicker.Preview },
        onOpenExcluded = { picker = FolderPicker.Excluded },
        onSave = ::save,
        onDelete = { if (canMutate()) confirmDelete = true },
        onBack = ::back,
    )

    if (confirmDelete && existing != null && canMutate()) {
        ChatFolderDeleteDialog(
            folderName = chatFolderDisplayName(existing),
            onDismiss = { confirmDelete = false },
            onConfirm = ::delete,
        )
    }

    if (discard) {
        val dismiss = {
            discard = false
            pendingRouteExit = null
        }
        FolderDraftDiscardDialog(pendingRouteExit, dismiss, onClose)
    }
    picker?.let { mode ->
        ChatFolderChatSelection(
            mode = mode,
            rows = rememberChatFolderPickerRows(mode, appState, memberHexes, preview.rows, excludedIds),
            selection = ChatFolderPickerSelection(memberHexes, manualChatIds),
            onToggle = { id ->
                if (mode == FolderPicker.People) {
                    memberHexes = memberHexes.toggled(id)
                } else {
                    manualChatIds = manualChatIds.toggled(id)
                }
            },
            onRestore = { id ->
                if (canMutate() && folderId != null && store.restoreExcludedChat(accountRef, folderId, id)) {
                    // The store keeps a member's claim; mirror it so the next autosave does not drop it.
                    val chat = id.lowercase(Locale.ROOT)
                    if (chat in store.membershipFor(accountRef, folderId)) manualChatIds = manualChatIds + chat
                }
            },
            onDismiss = { picker = null },
            appState = appState,
        )
    }
}

/** Shows the shared discard prompt and clears retained page state only after confirmed navigation. */
@Composable
private fun FolderDraftDiscardDialog(
    confirmation: ShellLeaveConfirmation?,
    dismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val clearState = LocalDiscardSettingsPageState.current
    SettingsDraftDiscardDialog(
        onDiscard = { discardFolderDraft(dismiss, confirmation, clearState, onClose) },
        onKeepEditing = dismiss,
    )
}

/** Confirms discarding a new folder for the current editor or for a pending shell navigation. */
private fun discardFolderDraft(
    dismiss: () -> Unit,
    confirmation: ShellLeaveConfirmation?,
    clearState: () -> Unit,
    onClose: () -> Unit,
) {
    dismiss()
    if (confirmation == null) onClose() else confirmation.proceed(clearState)
}

/** Live preview rows paired with whether account-wide pending sends have hydrated for the editor. */
private data class FolderPreviewState(
    val rows: List<WhiteNoisePickerItem>,
    val pendingSendsHydrated: Boolean,
)

/** Memoizes the live folder editor preview and registers editor demand for pending-send hydration. */
@Composable
@Suppress("LongParameterList")
private fun rememberFolderPreviewState(
    appState: WhiteNoiseAppState,
    accountRef: String,
    source: List<ChatListItem>,
    manualChatIds: Set<String>,
    excludedChatIds: Set<String>,
    rule: ChatFolderRule,
    activeHex: String?,
    profileRevision: Any?,
    groupTitleCopy: GroupTitleCopy,
    sort: ChatFolderSort,
    storeState: Any,
): FolderPreviewState {
    val needsPendingSends =
        remember(rule.smartFilter) {
            rule.smartFilter
                ?.let { SmartFolderCodec.decode(it)?.takeIf(SmartFolderCodec::valid) }
                ?.references(FolderField.PENDING_SEND) == true
        }
    val runtimeGeneration = appState.runtimeGeneration
    DisposableEffect(appState, accountRef, runtimeGeneration, needsPendingSends) {
        val release =
            if (needsPendingSends) {
                appState.chatsController?.smartFolderSummary?.acquireEditorDemand(accountRef, runtimeGeneration)
            } else {
                null
            }
        onDispose { release?.invoke() }
    }
    val smartFolderFacts = appState.smartFolderAccountFacts(accountRef)
    val rows =
        remember(
            source,
            manualChatIds,
            excludedChatIds,
            rule,
            activeHex,
            profileRevision,
            groupTitleCopy,
            sort,
            storeState,
            smartFolderFacts,
        ) {
            val ids =
                chatFolderChatIds(
                    items = source,
                    manualChatIds = manualChatIds,
                    excludedChatIds = excludedChatIds,
                    rule = rule.takeIf { it != ChatFolderRule() },
                    activeAccountIdHex = activeHex,
                    isMuted = { groupIdHex -> source.any { it.group.groupIdHex == groupIdHex && it.engineMuted() } },
                    displayTitle = { chatListItemDisplayTitle(it, appState, groupTitleCopy) },
                    accountFacts = smartFolderFacts,
                )
            dev.ipf.whitenoise.android.ui.chats
                .sortFolderChats(
                    source.filter { it.group.groupIdHex.lowercase(Locale.ROOT) in ids },
                    sort,
                    activeHex,
                ) { chatListItemDisplayTitle(it, appState, groupTitleCopy) }
                .map { chatPickerItem(it, chatListItemDisplayTitle(it, appState, groupTitleCopy)) }
        }
    return FolderPreviewState(rows = rows, pendingSendsHydrated = smartFolderFacts.pendingSendGroupIds != null)
}
