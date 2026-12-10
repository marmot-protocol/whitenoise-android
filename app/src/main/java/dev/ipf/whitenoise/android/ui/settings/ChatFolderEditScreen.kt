package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.allLoadedFolderChats
import dev.ipf.whitenoise.android.state.chatFolderSource
import dev.ipf.whitenoise.android.ui.chats.chatPickerItem
import dev.ipf.whitenoise.android.ui.chats.newchat.deriveRecipientCandidates
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEntityPickerSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.util.Locale

internal const val CHAT_FOLDER_EDIT_CONTENT_TAG = "chat-folder-edit-content"

/**
 * Create/edit form for one chat folder: name and description, Included Chats, the automatic rules (People,
 * Keyword, category switches) and a live Preview. A new folder persists only on Save, and Back asks before
 * discarding it (M027, M028). An existing folder saves every valid edit as it happens and on leaving, so Back
 * returns directly; a blank name or invalid rule keeps the last saved value.
 */
@Composable
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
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
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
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
    var pendingPlaybackSource by remember { mutableStateOf<(() -> Unit)?>(null) }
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

    /** Back leaves an existing folder after saving it, and confirms discarding a dirty new draft. */
    fun back() {
        when {
            confirmDelete -> confirmDelete = false
            folderId != null -> {
                autosave()
                // A failed save keeps the editor open once so the error is seen; Back again leaves.
                if (!failed || missing || backRetryFailed) onClose() else backRetryFailed = true
            }
            dirty -> discard = true
            else -> onClose()
        }
    }

    dev.ipf.whitenoise.android.ui.conversation.PlaybackSourceLeaveGuard { proceed ->
        autosave()
        if (folderId == null && dirty) {
            pendingPlaybackSource = proceed
            discard = true
        } else {
            proceed()
        }
    }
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
    val profileRevision = appState.profileRevisionForCompose
    val source = chatFolderSource(rule, appState.chatListItems, appState.archivedChatListItems)
    val pickerSource =
        remember(appState.chatListItems, appState.archivedChatListItems) {
            allLoadedFolderChats(appState.chatListItems, appState.archivedChatListItems)
        }
    val chatRows =
        remember(pickerSource, profileRevision, groupTitleCopy) {
            pickerSource.map { chatPickerItem(it, chatListItemDisplayTitle(it, appState, groupTitleCopy)) }
        }
    val memberRows =
        remember(appState.chatListItems, activeHex, profileRevision) {
            deriveRecipientCandidates(appState, activeHex).map { candidate ->
                WhiteNoisePickerItem(
                    id = candidate.accountIdHex.lowercase(Locale.ROOT),
                    title = candidate.displayName,
                    avatarSeed = candidate.accountIdHex,
                    avatarUrl = appState.contactAvatarSource(candidate.accountIdHex),
                )
            }
        }
    val excludedIds = remember(folderId, storeState) { folderId?.let { store.excludedChats(accountRef, it) }.orEmpty() }
    val unavailableChat = stringResource(R.string.folder_excluded_unavailable_chat)
    // An exclusion can outlive its chat; list it anyway so it can still be lifted.
    val excludedRows =
        remember(chatRows, excludedIds, unavailableChat) {
            val known = chatRows.filter { it.id.lowercase(Locale.ROOT) in excludedIds }
            val knownIds = known.mapTo(HashSet()) { it.id.lowercase(Locale.ROOT) }
            known + (excludedIds - knownIds).sorted().map { WhiteNoisePickerItem(id = it, title = unavailableChat) }
        }
    val excludedRowIds = remember(excludedRows) { excludedRows.mapTo(HashSet()) { it.id } }
    val previewRows =
        remember(source, manualChatIds, rule, activeHex, profileRevision, groupTitleCopy, sort, storeState) {
            val ids =
                chatFolderChatIds(
                    items = source,
                    manualChatIds = manualChatIds,
                    excludedChatIds = folderId?.let { store.excludedChats(accountRef, it) }.orEmpty(),
                    rule = rule.takeIf { it != ChatFolderRule() },
                    activeAccountIdHex = activeHex,
                    isMuted = { groupIdHex -> source.any { it.group.groupIdHex == groupIdHex && it.engineMuted() } },
                    displayTitle = { chatListItemDisplayTitle(it, appState, groupTitleCopy) },
                )
            dev.ipf.whitenoise.android.ui.chats
                .sortFolderChats(
                    source.filter { it.group.groupIdHex.lowercase(Locale.ROOT) in ids },
                    sort,
                    activeHex,
                ) { chatListItemDisplayTitle(it, appState, groupTitleCopy) }
                .map { chatPickerItem(it, chatListItemDisplayTitle(it, appState, groupTitleCopy)) }
        }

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
                excludedChatCount = excludedRows.size,
                peopleCount = memberHexes.size,
                previewCount = previewRows.size,
                advancedRules = smartPayload != null,
                canSave =
                    name.text.isNotBlank() &&
                        !missing &&
                        !submitted &&
                        canMutate() &&
                        smartRuleValid,
                canDelete = folderId != null && !missing && !submitted && canMutate(),
                error =
                    when {
                        missing -> stringResource(R.string.folder_unavailable)
                        deleteFailed -> stringResource(R.string.folder_delete_failed)
                        failed && folderId != null -> stringResource(R.string.folder_autosave_failed)
                        failed -> stringResource(R.string.folder_save_failed)
                        folderId != null && name.text.isBlank() -> stringResource(R.string.folder_name_required)
                        else -> null
                    },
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
        rulesContent = {
            SmartFolderRulePanel(
                state =
                    SmartFolderPanelState(
                        smartPayload != null,
                        smartRoot,
                        confirmSimpleReplacement = rule != ChatFolderRule(),
                    ),
                people = memberRows,
                resolveKey = { input -> appState.accountIdHex(input).takeIf { canMutate() } },
                onChange = { tree -> if (canMutate()) smartPayload = SmartFolderCodec.encode(tree) },
                legacyControls = {
                    LegacyFolderRuleControls(
                        keyword,
                        unreadOnly,
                        includeMuted,
                        groupsOnly,
                        archivedOnly,
                        unreadMentionsOnly,
                        directChatsOnly,
                        pinnedOnly,
                        memberHexes.size,
                        onUnread = { unreadOnly = it },
                        onMuted = { includeMuted = it },
                        onGroups = {
                            groupsOnly = it
                            if (it) directChatsOnly = false
                        },
                        onArchived = { archivedOnly = it },
                        onMentions = { unreadMentionsOnly = it },
                        onDirect = {
                            directChatsOnly = it
                            if (it) {
                                groupsOnly =
                                    false
                            }
                        },
                        onPinned = { pinnedOnly = it },
                        onPeople = { picker = FolderPicker.People },
                    )
                },
            )
        },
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
        ChatFolderDiscardDialog(
            onDiscard = {
                val proceed = pendingPlaybackSource
                pendingPlaybackSource = null
                discard = false
                if (proceed != null) proceed() else onClose()
            },
            onKeepEditing = {
                discard = false
                pendingPlaybackSource = null
            },
        )
    }
    picker?.let { mode ->
        WhiteNoiseEntityPickerSheet(
            title =
                stringResource(
                    when (mode) {
                        FolderPicker.People -> R.string.chat_folder_people
                        FolderPicker.Preview -> R.string.folder_preview
                        FolderPicker.Chats -> R.string.folder_included_chats
                        FolderPicker.Excluded -> R.string.folder_excluded_chats
                    },
                ),
            description =
                when (mode) {
                    FolderPicker.Chats -> stringResource(R.string.folder_manual_hint)
                    FolderPicker.Excluded -> stringResource(R.string.folder_excluded_hint)
                    else -> null
                },
            items =
                when (mode) {
                    FolderPicker.People -> memberRows
                    FolderPicker.Preview -> previewRows
                    FolderPicker.Chats -> chatRows
                    FolderPicker.Excluded -> excludedRows
                },
            onDismiss = { picker = null },
            onSelect =
                when (mode) {
                    FolderPicker.Preview -> null
                    FolderPicker.Excluded ->
                        { id ->
                            if (canMutate() && folderId != null) store.restoreExcludedChat(accountRef, folderId, id)
                        }
                    FolderPicker.People -> { hex -> memberHexes = memberHexes.toggled(hex) }
                    FolderPicker.Chats -> { id -> manualChatIds = manualChatIds.toggled(id) }
                },
            selectedIds =
                when (mode) {
                    FolderPicker.People -> memberHexes
                    FolderPicker.Excluded -> excludedRowIds
                    else -> manualChatIds
                },
            multiple = true,
            onDone = { picker = null },
            searchTag = "folder.pickerSearch",
            rowTagPrefix = "folder.choice",
            appState = appState,
        )
    }
}

/** The form without any store access, so tests can render every draft. */
@Composable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
internal fun ChatFolderEditContent(
    state: ChatFolderEditFormState,
    onUnreadOnlyChange: (Boolean) -> Unit,
    onIncludeMutedChange: (Boolean) -> Unit,
    onGroupsOnlyChange: (Boolean) -> Unit,
    onArchivedOnlyChange: (Boolean) -> Unit,
    onOpenManualChats: () -> Unit,
    onOpenPeople: () -> Unit,
    onOpenPreview: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
    onUnreadMentionsOnlyChange: (Boolean) -> Unit,
    onDirectChatsOnlyChange: (Boolean) -> Unit,
    onPinnedOnlyChange: (Boolean) -> Unit,
    rulesContent: (@Composable () -> Unit)? = null,
    onShowWhenEmptyChange: (Boolean) -> Unit = {},
    onSortChange: (ChatFolderSort) -> Unit = {},
    onIncludeAllChange: (Boolean) -> Unit = {},
    onOpenExcluded: () -> Unit = {},
) {
    SettingsScaffold(
        title = stringResource(if (state.isNew) R.string.folder_new_title else R.string.folder_edit),
        onBack = onBack,
        modifier = Modifier.imePadding(),
        topBarActions = {
            // An existing folder saves as it is edited, so only a new folder has a Save action.
            if (state.isNew) ChatFolderSaveAction(state.canSave, onSave)
        },
    ) {
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxSize().testTag(CHAT_FOLDER_EDIT_CONTENT_TAG),
            contentPadding = PaddingValues(bottom = WhiteNoiseSpacing.Section),
        ) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin),
                    verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
                ) {
                    WhiteNoiseTextField(
                        state = state.name,
                        emojiAction = true,
                        modifier = Modifier.fillMaxWidth().testTag("folder.name"),
                        label = { Text(stringResource(R.string.chat_folder_name)) },
                        lineLimits = TextFieldLineLimits.SingleLine,
                    )
                    state.error?.let { error ->
                        Text(
                            error,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
            if (!state.advancedRules) {
                item {
                    SettingsGroup {
                        row("all") { context ->
                            SettingsSwitch(
                                context,
                                stringResource(R.string.folder_all_active),
                                state.includeAll,
                                onIncludeAllChange,
                                modifier = Modifier.testTag("folder.includeAll"),
                                explanation = stringResource(R.string.explanation_organize_folder_include_all),
                                leading = { SettingsLeadingIcon(R.drawable.ic_forum) },
                            )
                        }
                    }
                }
            }
            item {
                SettingsGroup {
                    row("chats") { context ->
                        SettingsLink(
                            context = context,
                            title =
                                stringResource(
                                    if (rulesContent != null) {
                                        R.string.smart_folder_always_include
                                    } else {
                                        R.string.folder_included_chats
                                    },
                                ),
                            onClick = onOpenManualChats,
                            value = state.manualChatCount.toString(),
                            modifier = Modifier.testTag("folder.includedChats"),
                            explanation = stringResource(R.string.explanation_organize_folder_included_chats),
                            leading = { SettingsLeadingIcon(R.drawable.ic_playlist_add_check) },
                        )
                    }
                }
                if (state.excludedChatCount > 0) {
                    SettingsGroup {
                        row("excluded") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.folder_excluded_chats),
                                onClick = onOpenExcluded,
                                value = state.excludedChatCount.toString(),
                                modifier = Modifier.testTag("folder.excludedChats"),
                                explanation = stringResource(R.string.folder_excluded_hint),
                                leading = { SettingsLeadingIcon(R.drawable.ic_block) },
                            )
                        }
                    }
                }
                if (rulesContent == null) SettingsExplainer(stringResource(R.string.folder_manual_hint))
            }
            if (rulesContent != null) {
                item { rulesContent() }
            } else {
                item {
                    SettingsSection(stringResource(R.string.folder_rules))
                    SettingsGroup {
                        row("people") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.chat_folder_people),
                                onClick = onOpenPeople,
                                value = state.peopleCount.toString(),
                                explanation = stringResource(R.string.explanation_organize_folder_people),
                                leading = { SettingsLeadingIcon(R.drawable.ic_person) },
                            )
                        }
                    }
                }
                item {
                    Column(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin)) {
                        WhiteNoiseTextField(
                            state = state.keyword,
                            modifier = Modifier.fillMaxWidth().testTag("folder.keyword"),
                            label = { Text(stringResource(R.string.chat_folder_keyword_label)) },
                            supportingText = { Text(stringResource(R.string.folder_keyword_hint)) },
                            lineLimits = TextFieldLineLimits.SingleLine,
                        )
                    }
                }
                item {
                    SettingsGroup {
                        row("unread") { context ->
                            val title = stringResource(R.string.chat_folder_unread_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.unreadOnly,
                                onUnreadOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_mark_unread) },
                                explanation = stringResource(R.string.explanation_organize_folder_unread_only),
                            )
                        }
                        row("mentions") { context ->
                            val title = stringResource(R.string.chat_folder_unread_mentions_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.unreadMentionsOnly,
                                onUnreadMentionsOnlyChange,
                                explanation = stringResource(R.string.explanation_organize_folder_mentions_only),
                                leading = { SettingsLeadingIcon(R.drawable.ic_alternate_email) },
                            )
                        }
                        row("pinned") { context ->
                            val title = stringResource(R.string.chat_folder_pinned_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.pinnedOnly,
                                onPinnedOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_push_pin) },
                                explanation = stringResource(R.string.explanation_organize_folder_pinned_only),
                            )
                        }
                    }
                }
                item {
                    SettingsGroup {
                        row("groups") { context ->
                            val title = stringResource(R.string.chat_folder_groups_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.groupsOnly,
                                onGroupsOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_group) },
                                explanation = stringResource(R.string.explanation_organize_folder_groups_only),
                            )
                        }
                        row("direct") { context ->
                            val title = stringResource(R.string.chat_folder_direct_chats_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.directChatsOnly,
                                onDirectChatsOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_chat) },
                                explanation = stringResource(R.string.explanation_organize_folder_direct_only),
                            )
                        }
                        row("archived") { context ->
                            val title = stringResource(R.string.chat_folder_archived_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.archivedOnly,
                                onArchivedOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_archive) },
                                explanation = stringResource(R.string.explanation_organize_folder_archived_only),
                            )
                        }
                        row("muted") { context ->
                            val title = stringResource(R.string.chat_folder_include_muted)
                            SettingsSwitch(
                                context,
                                title,
                                state.includeMuted,
                                onIncludeMutedChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_notifications_off) },
                                explanation = stringResource(R.string.explanation_organize_folder_include_muted),
                            )
                        }
                    }
                    SettingsExplainer(stringResource(R.string.folder_rule_hint))
                }
            }
            item {
                if (rulesContent == null) SettingsSection(stringResource(R.string.folder_preview))
                SettingsGroup {
                    row("preview") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.folder_preview),
                            modifier = Modifier.testTag("folder.preview"),
                            explanation = stringResource(R.string.explanation_organize_folder_preview),
                            onClick = onOpenPreview,
                            value = if (rulesContent != null) state.previewCount.toString() else null,
                            subtitle =
                                if (rulesContent != null || state.advancedRules) {
                                    null
                                } else {
                                    pluralStringResource(
                                        R.plurals.chat_folder_chat_count,
                                        state.previewCount,
                                        state.previewCount,
                                    )
                                },
                            leading = { SettingsLeadingIcon(R.drawable.ic_visibility) },
                        )
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin)) {
                    folderDescription(state.description)
                }
            }
            item {
                SettingsGroup {
                    row("showWhenEmpty") { context ->
                        SettingsSwitch(
                            context = context,
                            title = stringResource(R.string.folder_show_when_empty),
                            checked = state.showWhenEmpty,
                            onCheckedChange = onShowWhenEmptyChange,
                            modifier = Modifier.testTag("folder.showWhenEmpty"),
                            explanation = stringResource(R.string.explanation_organize_folder_show_when_empty),
                            leading = { SettingsLeadingIcon(R.drawable.ic_folder_open) },
                        )
                    }
                }
            }
            item {
                SettingsSection(stringResource(R.string.folder_sort_title))
                SettingsGroup {
                    ChatFolderSort.entries.forEach { sort ->
                        row(sort.name) { context ->
                            SettingsChoice(
                                context = context,
                                title = stringResource(folderSortLabel(sort)),
                                selected = state.sort == sort,
                                onClick = { onSortChange(sort) },
                                modifier = Modifier.testTag("folder.sort.${sort.name}"),
                                explanation = stringResource(folderSortExplanation(sort)),
                            )
                        }
                    }
                }
                SettingsExplainer(stringResource(R.string.folder_sort_hint))
            }
            if (!state.isNew) {
                item {
                    Spacer(Modifier.height(WhiteNoiseSpacing.Section))
                    SettingsGroup {
                        row("delete") { context ->
                            SettingsAction(
                                context = context,
                                title = stringResource(R.string.folder_delete_action),
                                onClick = onDelete,
                                modifier = Modifier.testTag("folder.delete"),
                                explanation = stringResource(R.string.explanation_organize_folder_delete),
                                enabled = state.canDelete,
                                destructive = true,
                                leading = {
                                    SettingsLeadingIcon(R.drawable.ic_delete, tint = MaterialTheme.colorScheme.error)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
