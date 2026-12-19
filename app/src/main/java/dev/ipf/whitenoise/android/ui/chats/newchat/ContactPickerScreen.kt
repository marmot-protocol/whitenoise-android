package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.isValidPastedNpub
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.ProvideLookalikeRows
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectedFilter
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionConfirmBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.common.rememberSelectedFilterState
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.automirrored.filled.ArrowForward
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutBlocker
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import java.util.Locale

/** The pinned confirm button, which opens the review step where the flow has one. */
internal const val CONTACT_PICKER_CONFIRM_TAG = "contact_picker.confirm"

/**
 * Multi-select people picker shared by a conversation's Share user flow and the group
 * details Add Members flow. Selection lives in the caller's [selected] list so
 * flows can carry it across steps. While shown it holds the hardware keyboard shortcuts.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ContactPickerScreen(
    appState: WhiteNoiseAppState,
    title: String,
    selected: SnapshotStateList<RecipientSearch.Candidate>,
    onBack: () -> Unit,
    onConfirm: () -> Unit,
    confirmIcon: ImageVector = Icons.AutoMirrored.Filled.ArrowForward,
    confirmLabel: String = stringResource(R.string.next),
    busy: Boolean = false,
    // A caller whose confirmation hands work to the background can keep Back available while busy.
    backEnabled: Boolean = !busy,
    // When true the confirm FAB is enabled with no members selected, so the
    // group-creation flow can proceed to naming and create a name-first group
    // (members added later). Add-members and other pickers keep requiring a
    // selection (default false).
    allowEmptyConfirm: Boolean = false,
    // Add-member paste/scan is an unambiguous target selection; group creation
    // keeps the old manual selection behavior for identifier queries.
    autoSelectResolvedIdentifier: Boolean = false,
    excludeAccountIdHexes: Set<String> = emptySet(),
    footer: (@Composable () -> Unit)? = null,
    initialAdminIds: Set<String> = emptySet(),
    onInitialAdminChange: ((RecipientSearch.Candidate, Boolean) -> Unit)? = null,
    reviewGroup: MemberReviewGroup? = null,
    reviewDescription: String? = null,
    // Callers whose selection survives recreation pass saveable review state so an open review survives with it.
    reviewOpen: MutableState<Boolean>? = null,
    // A picker that overlays a chat and returns to it, like Share user, leads with Close; pushed steps keep Back.
    navigation: WhiteNoiseTopBarNavigation = WhiteNoiseTopBarNavigation.Back,
) {
    val queryState = rememberTextFieldState()
    val query = queryState.text.toString()
    var showScanner by remember { mutableStateOf(false) }
    // The selection is owned by the caller. Without caller-owned review state,
    // keep this navigation state in the same lifetime as a non-saveable
    // selection so recreation cannot restore an empty review over a rebuilt picker.
    val ownReview =
        remember(appState.activeAccountRef, appState.runtimeGeneration, reviewGroup?.id) { mutableStateOf(false) }
    var reviewingSelection by (reviewOpen ?: ownReview)
    var searchRetry by remember { mutableIntStateOf(0) }
    val resolution = rememberRecipientResolution(query, appState, searchRetry)
    val addressQuery = ChatListIdentifierSearch.classify(query) is ChatListIdentifierSearch.Identifier.Nip05

    // Installed unconditionally: a disabled handler would let back fall
    // through to the Activity while a mutation is mid-flight.
    BackHandler {
        if (backEnabled) {
            if (reviewingSelection) reviewingSelection = false else onBack()
        }
    }
    // The picker is drawn in the activity window over its caller, so it holds the hardware shortcuts as Back holds
    // the screen beneath: Ctrl+F or Ctrl+N must not leave a conversation behind it and drop the selection (#4005).
    HardwareShortcutBlocker()

    if (reviewingSelection && reviewGroup == null) {
        SelectedMembersReviewScreen(
            members = selected,
            appState = appState,
            busy = busy,
            onBack = { reviewingSelection = false },
            onRemove = { member ->
                onInitialAdminChange?.invoke(member, false)
                selected.removeAll { it.accountIdHex.equals(member.accountIdHex, ignoreCase = true) }
                if (selected.isEmpty()) reviewingSelection = false
            },
            onConfirm = onConfirm,
            confirmIcon = confirmIcon,
            confirmLabel = confirmLabel,
            initialAdminIds = initialAdminIds,
            onInitialAdminChange = onInitialAdminChange,
        )
        return
    }

    if (reviewingSelection && reviewGroup != null) {
        GroupMembersReviewDialog(
            appState = appState,
            groups = listOf(reviewGroup),
            members = selected,
            busy = busy,
            onDismiss = { reviewingSelection = false },
            onConfirm = {
                reviewingSelection = false
                onConfirm()
            },
            confirmLabel = stringResource(groupReviewAddMembersLabel(selected.size)),
            initialAdminIds = initialAdminIds,
            onInitialAdminChange = onInitialAdminChange,
            description = reviewDescription,
        )
    }

    val activeHex = appState.activeAccount?.accountIdHex
    val candidates =
        remember(appState.chatListItems, activeHex, appState.profileRevisionForCompose) {
            deriveRecipientCandidates(appState, activeHex)
        }
    val identifierQuery = query.isNotBlank() && !isPlainNameQuery(query, appState::accountIdHexForMention)
    val directoryQuery = query.takeIf { resolution.resolvedHex == null }.orEmpty()
    val userSearch by rememberRecipientUserSearchState(directoryQuery, appState, searchRetry)
    val discovered = userSearch.candidates
    val followedIds = userSearch.followedAccountIds
    val directory =
        remember(query, resolution.resolvedHex, candidates, discovered, followedIds, activeHex, excludeAccountIdHexes) {
            recipientDirectoryMatches(
                query = query,
                resolvedHex = resolution.resolvedHex,
                known = candidates,
                discovered = discovered,
                activeAccountIdHex = activeHex,
                excludeAccountIdHexes = excludeAccountIdHexes,
                followedAccountIds = followedIds,
                accountIdHex = appState::accountIdHexForMention,
            )
        }
    val selection = selected.toList()
    val (selectedHexes, pinSelection, matches) = rememberContactPickerMatches(selection, directory, query)
    val canConfirm = (allowEmptyConfirm || selected.isNotEmpty()) && !busy
    // Selected (N) narrows the list to the picked people; an emptied selection returns to the whole list.
    var showSelectedFilter by rememberSelectedFilterState(
        appState.activeAccountRef,
        appState.runtimeGeneration,
        selectedCount = selected.size,
        query = query,
    )
    val showingSelected = showSelectedFilter && selected.isNotEmpty()

    val listState = rememberLazyListState()
    val addingMembers = reviewGroup != null

    /** Toggles an eligible candidate in the selection owned by this picker. */
    fun toggle(candidate: RecipientSearch.Candidate) {
        val hex = candidate.accountIdHex
        if (selected.removeAll { it.accountIdHex.equals(hex, ignoreCase = true) }) {
            // In All the unchecked row moves into the directory. In Selected the other rows stay in place.
            if (!showingSelected && query.isBlank()) listState.requestScrollToItem(0)
            if (addingMembers && identifierQuery) queryState.replaceRecipientText("")
        } else {
            val picked = if (addingMembers) candidate.forGroupSelection(appState) else candidate
            selected.add(if (addingMembers) 0 else selected.size, picked)
            listState.requestScrollToItem(0)
            queryState.replaceRecipientText("")
        }
    }

    // Register the plain picker body without inventing a border; the app bar stays outside the reveal.
    val pickerBody =
        dev.ipf.whitenoise.android.ui.settings
            .rememberSettingsNativeSurface(
                destination = "contact-picker",
                shape = androidx.compose.ui.graphics.RectangleShape,
                strokeColor = androidx.compose.ui.graphics.Color.Unspecified,
            ).first
    WhiteNoiseScaffold(
        modifier = Modifier.imePadding().exposePerformanceTestTags(),
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets,
        topBar = {
            WhiteNoiseTopBar(
                title = title,
                onBack = onBack,
                navigation = navigation,
                navigationEnabled = backEnabled,
            )
        },
        bottomBar = {
            WhiteNoiseSelectionConfirmBar(
                label = confirmLabel,
                count = selected.size,
                enabled = canConfirm,
                busy = busy,
                icon = confirmIcon,
                onClick = {
                    if (canConfirm) {
                        if (onInitialAdminChange != null || reviewGroup != null) {
                            reviewingSelection = true
                        } else {
                            onConfirm()
                        }
                    }
                },
                // The outer performance selector wins in benchmark builds; other builds keep the stable tag.
                buttonModifier =
                    Modifier
                        .performanceTestTag(PerformanceTestTags.CONTACT_PICKER_NEXT)
                        .testTag(CONTACT_PICKER_CONFIRM_TAG),
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .then(pickerBody),
        ) {
            RecipientSearchField(
                isValidNpub = { npub -> appState.accountIdHexForMention(npub) != null || isValidPastedNpub(npub) },
                state = queryState,
                placeholder = stringResource(R.string.search_people_hint),
                onPasteRejected = { appState.present(R.string.error_invalid_identity_reference) },
                onScanQr = { showScanner = true },
                modifier = Modifier.padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
            )
            WhiteNoiseSelectedFilter(
                selectedCount = selected.size,
                showingSelected = showingSelected,
                onShowSelected = { queryState.switchSelectedFilter(it) { show -> showSelectedFilter = show } },
                tagPrefix = "contact_picker.filter",
            )
            // The bar's tint follows the list position, so a search that shrinks the list to the top clears it.
            ContactPickerList(appState, listState, Modifier.weight(1f)) {
                if (showingSelected || pinSelection) {
                    if (!showingSelected && matches.isNotEmpty()) {
                        item { SectionHeader(stringResource(R.string.selected)) }
                    }
                    contactPickerSelectedRows(appState, selection, busy, addingMembers, ::toggle)
                    if (showingSelected || matches.isEmpty()) return@ContactPickerList
                }
                if (recipientAddressLookupFailed(query, resolution.state)) {
                    item { RecipientAddressLookupFeedback(busy) { searchRetry++ } }
                }
                // A pasted/scanned self identifier is dropped like the browse
                // list drops the active account, landing on "No matches".
                val resolvedHex =
                    resolution.resolvedHex?.takeUnless { it.equals(activeHex, ignoreCase = true) }
                if (identifierQuery && resolution.state == RecipientPreviewState.Resolving && matches.isEmpty()) {
                    item { ResolvingContactRow() }
                } else if (identifierQuery && resolvedHex != null) {
                    item {
                        val alreadyMember =
                            groupContainsResolvedMember(
                                memberHexes = excludeAccountIdHexes.toList(),
                                resolvedHex = resolvedHex,
                            )
                        val resolvedAccountIdHex = resolvedHex.lowercase(Locale.ROOT)
                        val isSelected = resolvedAccountIdHex in selectedHexes
                        val candidate =
                            RecipientSearch.Candidate(
                                accountIdHex = resolvedAccountIdHex,
                                displayName = appState.displayName(resolvedAccountIdHex),
                                npub = appState.npubForDisplay(resolvedAccountIdHex),
                            )
                        if (
                            shouldAutoSelectResolvedIdentifier(
                                autoSelectResolvedIdentifier = autoSelectResolvedIdentifier,
                                busy = busy,
                                alreadyMember = alreadyMember,
                                isSelected = isSelected,
                            )
                        ) {
                            LaunchedEffect(resolvedAccountIdHex) {
                                toggle(candidate)
                            }
                        }
                        val (profileModifier, profileClick) = rememberCandidateProfileClick(appState, candidate)
                        RecipientPersonRow(
                            person =
                                NewMessagePerson(
                                    candidate.copy(npub = appState.npubForDisplay(resolvedAccountIdHex)),
                                    if (alreadyMember) {
                                        stringResource(R.string.add_member_already_in_group, candidate.displayName)
                                    } else {
                                        appState.shortNpub(resolvedAccountIdHex).takeIf { it.isNotBlank() }
                                    },
                                    appState.contactAvatarSource(resolvedAccountIdHex),
                                ),
                            modifier = profileModifier,
                            followedAccount = resolvedAccountIdHex,
                            readyAccount = resolvedAccountIdHex,
                            selectionState = isSelected || alreadyMember,
                            enabled = !busy && !alreadyMember,
                            onClick = { toggle(candidate) },
                            onLongClick = profileClick,
                            wrapPublicKey = addingMembers,
                            publicKeyCopyEnabled = !busy,
                        )
                    }
                } else if (matches.isEmpty()) {
                    contactPickerEmptyState(userSearch, query.isBlank())
                } else {
                    item { SectionHeader(stringResource(R.string.contacts)) }
                    itemsIndexed(matches, key = { _, person -> person.accountIdHex }) { index, candidate ->
                        val isSelected = candidate.accountIdHex.lowercase(Locale.ROOT) in selectedHexes
                        val (profileModifier, profileClick) = rememberCandidateProfileClick(appState, candidate)
                        val subtitle =
                            when {
                                addressQuery -> stringResource(R.string.user_search_address_result)
                                candidate.isFollowing -> stringResource(R.string.user_search_you_follow)
                                candidate.searchProfile != null -> stringResource(R.string.user_search_result)
                                else -> appState.shortNpub(candidate.accountIdHex).takeIf { it.isNotBlank() }
                            }
                        RecipientPersonRow(
                            person =
                                NewMessagePerson(
                                    candidate.copy(npub = appState.npubForDisplay(candidate.accountIdHex)),
                                    subtitle,
                                    appState.contactAvatarSource(candidate.accountIdHex)
                                        ?: ProfileSanitizer.protocolImageUrl(candidate.searchProfile?.picture),
                                ),
                            modifier = profileModifier,
                            index = index,
                            count = matches.size,
                            wrapPublicKey = addingMembers,
                            readyAccount = candidate.accountIdHex,
                            selectionState = isSelected,
                            enabled = !busy,
                            onClick = { toggle(candidate) },
                            onLongClick = profileClick,
                        )
                    }
                    if (userSearch.isSearching || resolution.state == RecipientPreviewState.Resolving) {
                        item { UserSearchStatusRow(R.string.user_search_searching, showProgress = true) }
                    } else if (userSearch.failed || userSearch.isIncomplete) {
                        item {
                            UserSearchStatusRow(
                                if (userSearch.failed) R.string.user_search_failed else R.string.user_search_incomplete,
                            )
                        }
                    }
                }
            }
            footer?.invoke()
        }
    }

    ContactPickerQrScanner(showScanner, appState, queryState) { showScanner = false }
}

private val LocalContactPickerScope = staticCompositionLocalOf<CoroutineScope?> { null }

/** Keep the same lazy list and selection while its account's trusted references refresh. */
@Composable
@Suppress("FunctionNaming")
private fun ContactPickerList(
    appState: WhiteNoiseAppState,
    listState: LazyListState,
    modifier: Modifier,
    content: LazyListScope.() -> Unit,
) {
    val pickerScope = rememberCoroutineScope()
    CompositionLocalProvider(LocalContactPickerScope provides pickerScope) {
        ProvideLookalikeRows(appState) {
            WhiteNoiseLazyColumn(
                modifier = modifier.fillMaxWidth().trackWhiteNoiseHeader(listState),
                state = listState,
                contentPadding = PaddingValues(bottom = Dimens.spaceXl),
                content = content,
            )
        }
    }
}

/** Hosts the contact picker's QR scanner with lifecycle, account, and latest-scan guards. */
@Composable
@Suppress("FunctionNaming")
private fun ContactPickerQrScanner(
    showScanner: Boolean,
    appState: WhiteNoiseAppState,
    queryState: androidx.compose.foundation.text.input.TextFieldState,
    onDismiss: () -> Unit,
) {
    val scanScope = rememberCoroutineScope()
    val scanAccountRef = appState.activeAccountRef
    val scanRuntime = appState.runtimeGeneration
    var pickerActive by remember { mutableStateOf(true) }
    var scanRequestToken by remember { mutableLongStateOf(0L) }
    DisposableEffect(Unit) { onDispose { pickerActive = false } }
    if (!showScanner) return
    QrScannerDialog(
        onDismiss = onDismiss,
        onScan = { raw ->
            onDismiss()
            val token = ++scanRequestToken
            applyRecipientQrScan(
                raw = raw,
                appState = appState,
                queryState = queryState,
                scope = scanScope,
                isCurrent = {
                    pickerActive &&
                        scanRequestToken == token &&
                        appState.activeAccountRef == scanAccountRef &&
                        appState.runtimeGeneration == scanRuntime
                },
            )
        },
    )
}

/** Auto-selects a resolved identifier only when asked and the row is idle, not a member and not yet selected. */
internal fun shouldAutoSelectResolvedIdentifier(
    autoSelectResolvedIdentifier: Boolean,
    busy: Boolean,
    alreadyMember: Boolean,
    isSelected: Boolean,
): Boolean = autoSelectResolvedIdentifier && !busy && !alreadyMember && !isSelected

/** Keep private nicknames out of the saved display name. The row reads them live from the active account. */
private fun RecipientSearch.Candidate.forGroupSelection(appState: WhiteNoiseAppState): RecipientSearch.Candidate {
    if (appState.contactNickname(accountIdHex) == null) return this
    val name = reviewMemberPublicName(searchProfile?.name) ?: reviewMemberPublicName(searchProfile?.displayName)
    return copy(displayName = name.orEmpty())
}

/** Memoizes normalized selected hexes and directory rows excluding pinned picks when browsing. */
@Composable
private fun rememberContactPickerMatches(
    selection: List<RecipientSearch.Candidate>,
    directory: List<RecipientSearch.Candidate>,
    query: String,
): Triple<Set<String>, Boolean, List<RecipientSearch.Candidate>> {
    val selectedHexes =
        remember(selection) {
            selection.mapTo(HashSet(selection.size)) { it.accountIdHex.lowercase(Locale.ROOT) }
        }
    val pinSelection = query.isBlank() && selectedHexes.isNotEmpty()
    val matches =
        remember(directory, pinSelection, selectedHexes) {
            if (pinSelection) directory.withoutPickedMembers(selectedHexes) else directory
        }
    return Triple(selectedHexes, pinSelection, matches)
}

/** A selected contact already has a keyed row above the directory. */
private fun List<RecipientSearch.Candidate>.withoutPickedMembers(selectedHexes: Set<String>) =
    filterNot { it.accountIdHex.lowercase(Locale.ROOT) in selectedHexes }

/** Show search status only when neither a selection nor a result is visible. */
private fun LazyListScope.contactPickerEmptyState(
    userSearch: RecipientUserSearchState,
    blankQuery: Boolean,
) {
    item {
        when {
            userSearch.isSearching ->
                UserSearchStatusRow(R.string.user_search_searching, showProgress = true)
            userSearch.failed -> UserSearchStatusRow(R.string.user_search_failed)
            userSearch.isIncomplete -> UserSearchStatusRow(R.string.user_search_incomplete)
            else ->
                WhiteNoiseEmptyState(
                    stringResource(R.string.no_matches),
                    if (blankQuery) stringResource(R.string.recipient_search_empty_hint) else null,
                )
        }
    }
}

/** Checked rows in Selected and above contacts in All. Match the public identity in group review. */
private fun LazyListScope.contactPickerSelectedRows(
    appState: WhiteNoiseAppState,
    members: List<RecipientSearch.Candidate>,
    busy: Boolean,
    addingMembers: Boolean,
    onToggle: (RecipientSearch.Candidate) -> Unit,
) {
    // Display the latest pick first, preserving the share caller's send order.
    val visible = if (addingMembers) members else members.asReversed()
    itemsIndexed(visible, key = { _, member -> member.accountIdHex }) { index, member ->
        val hex = member.accountIdHex
        val person = if (addingMembers) rememberGroupReviewPerson(appState, member) else null
        val npub = person?.identifier ?: appState.npubForDisplay(hex)
        val shortKey = IdentityFormatter.short(npub, prefix = 10, suffix = 8)
        val name =
            if (person == null) {
                selectedMemberDisplayName(member, appState)
            } else {
                person.publicName
                    ?: reviewMemberPublicName(member.displayName)?.takeIf { person.nickname == null }
                    ?: shortKey.ifBlank { stringResource(R.string.unknown) }
            }
        val nickname = person?.let { groupReviewNicknameLabel(it) }
        val (profileModifier, profileClick) = rememberCandidateProfileClick(appState, member)
        RecipientPersonRow(
            person =
                NewMessagePerson(
                    member.copy(displayName = name, npub = npub),
                    shortKey.takeIf { it.isNotBlank() },
                    if (person != null) {
                        person.picture
                    } else {
                        appState.contactAvatarSource(hex)
                            ?: ProfileSanitizer.protocolImageUrl(member.searchProfile?.picture)
                    },
                ),
            modifier = profileModifier,
            index = index,
            count = members.size,
            secondaryContent = nickname?.let { label -> { EmojiLabel(label) } },
            wrapPublicKey = addingMembers,
            isFollowed = false,
            followedAccount = hex,
            readyAccount = hex,
            selectionState = true,
            enabled = !busy,
            onClick = { onToggle(member) },
            onLongClick = profileClick,
            publicKeyCopyEnabled = !busy,
        )
    }
}

/** Long press that opens [candidate]'s profile, measured from the row so the profile opens from it. */
@Composable
private fun rememberCandidateProfileClick(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
): Pair<Modifier, () -> Unit> {
    val pickerScope = LocalContactPickerScope.current
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    return rememberMeasuredControlClick { origin ->
        appState.presentCandidateProfile(candidate, origin) {
            (pickerScope?.isActive != false) && appState.ownsRecipientPicker(account, runtime)
        }
    }
}
