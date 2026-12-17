package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.isValidPastedNpub
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openAccountProfileWith
import dev.ipf.whitenoise.android.state.presentAccountProfileAsync
import dev.ipf.whitenoise.android.state.resolveNostrEntityAccountIdHex
import dev.ipf.whitenoise.android.ui.account.startingAccount
import dev.ipf.whitenoise.android.ui.qr.QrScanOutcome
import dev.ipf.whitenoise.android.ui.qr.QrScanResult
import dev.ipf.whitenoise.android.ui.qr.QrScanUseCase
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.qr.warningToastRes
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.util.Locale

/** New-group-only picker; Add Members retains its separate selection and auto-resolution contract. */
@Composable
@Suppress("FunctionNaming") // Compose naming follows the framework convention.
internal fun NewGroupRecipientPickerScreen(
    appState: WhiteNoiseAppState,
    selected: SnapshotStateList<RecipientSearch.Candidate>,
    onBack: () -> Unit,
    onConfirm: () -> Unit,
    scannerContent: @Composable (onDismiss: () -> Unit, onScan: (String) -> Unit) -> Unit = { dismiss, scan ->
        QrScannerDialog(onDismiss = dismiss, onScan = scan)
    },
) {
    if (appState.signOutInProgress || appState.wipeInProgress) return
    key(appState.activeAccountRef, appState.runtimeGeneration) {
        NewGroupRecipientAccountScreen(appState, selected, onBack, onConfirm, scannerContent)
    }
}

/** Existing local/native recipient stream and resolution; every action rechecks the live account and screen. */
@Composable
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod") // Compose naming follows the framework convention.
private fun NewGroupRecipientAccountScreen(
    appState: WhiteNoiseAppState,
    selected: SnapshotStateList<RecipientSearch.Candidate>,
    onBack: () -> Unit,
    onConfirm: () -> Unit,
    scannerContent: @Composable (onDismiss: () -> Unit, onScan: (String) -> Unit) -> Unit,
) {
    val followedLabel = stringResource(R.string.user_search_you_follow)
    val resultLabel = stringResource(R.string.user_search_result)
    val account = appState.activeAccountRef
    val runtime = remember { appState.runtimeGeneration }
    val owner =
        remember {
            GroupCreationSession {
                account != null &&
                    appState.activeAccountRef == account &&
                    appState.runtimeGeneration == runtime &&
                    !appState.signOutInProgress &&
                    !appState.wipeInProgress
            }
        }
    DisposableEffect(owner) { onDispose { owner.dispose() } }
    val listState = rememberLazyListState()
    val queryState = rememberTextFieldState()
    val query = queryState.text.toString()
    var retry by remember { mutableIntStateOf(0) }
    var scannerSession by remember { mutableStateOf<Long?>(null) }
    var nextScannerSession by remember { mutableLongStateOf(0L) }
    var scanRequestToken by remember { mutableLongStateOf(0L) }
    val resolution = rememberRecipientResolution(query, appState, retry)
    val addressFallback =
        ChatListIdentifierSearch.classify(query) is ChatListIdentifierSearch.Identifier.Nip05 &&
            resolution.resolvedHex == null
    val addressResultLabel = stringResource(R.string.user_search_address_result)
    val directoryQuery = query.takeIf { resolution.resolvedHex == null }.orEmpty()
    val search by rememberRecipientUserSearchState(directoryQuery, appState, retry)
    val activeHex = appState.activeAccount?.accountIdHex
    val candidates =
        remember(appState.chatListItems, activeHex, appState.profileRevisionForCompose) {
            deriveRecipientCandidates(appState, activeHex)
        }
    val identifier = query.isNotBlank() && !isPlainNameQuery(query, appState::accountIdHexForMention)
    val resolvedHex = resolution.resolvedHex?.takeUnless { it.equals(activeHex, true) }
    val matches =
        if (identifier && resolution.resolvedHex != null) {
            resolvedHex
                ?.let { hex ->
                    listOf(RecipientSearch.Candidate(hex, appState.displayName(hex), appState.npubForDisplay(hex)))
                }.orEmpty()
        } else {
            recipientDirectoryMatches(
                query,
                resolution.resolvedHex,
                candidates,
                search.candidates,
                activeHex,
                followedAccountIds = search.followedAccountIds,
                accountIdHex = appState::accountIdHexForMention,
            )
        }

    /** Adds or removes a candidate, never the active account itself. */
    fun toggle(candidate: RecipientSearch.Candidate) {
        if (!owner.isCurrent() || candidate.accountIdHex.equals(activeHex, true)) return
        if (selected.any { it.accountIdHex.equals(candidate.accountIdHex, true) }) {
            selected.removeAll { it.accountIdHex.equals(candidate.accountIdHex, true) }
            if (query.isBlank()) listState.requestScrollToItem(0)
        } else {
            selected.add(candidate)
            listState.requestScrollToItem(0)
            queryState.replaceRecipientText("")
        }
    }

    /** Leaves the picker through [callback] after disposing the owner and the scanner. */
    fun leave(callback: () -> Unit) {
        if (!owner.isCurrent()) return
        scannerSession = null
        owner.dispose()
        callback()
    }

    BackHandler {
        if (owner.isCurrent()) {
            leave(onBack)
        }
    }
    NewGroupRecipientContent(
        queryState,
        people =
            matches.map { candidate ->
                val subtitle =
                    when {
                        addressFallback -> addressResultLabel
                        candidate.isFollowing -> followedLabel
                        candidate.searchProfile != null -> resultLabel
                        else -> appState.shortNpub(candidate.accountIdHex).takeIf { it.isNotBlank() }
                    }
                groupPickerPerson(appState, candidate, subtitle)
            },
        selected = selected.asReversed().map { groupPickerPerson(appState, it) },
        listState = listState,
        startingAs = startingAccount(appState, account, runtime),
        searching = resolution.state == RecipientPreviewState.Resolving || search.isSearching,
        failed = search.failed,
        incomplete = search.isIncomplete,
        actions =
            NewGroupRecipientActions(
                back = { leave(onBack) },
                confirm = { leave(onConfirm) },
                scan = {
                    if (owner.isCurrent()) {
                        scanRequestToken++
                        scannerSession = ++nextScannerSession
                    }
                },
                pasteRejected = {
                    if (owner.isCurrent()) appState.present(R.string.error_invalid_identity_reference)
                },
                retry = { if (owner.isCurrent()) retry++ },
                toggle = ::toggle,
                profile = { candidate, origin ->
                    if (owner.isCurrent()) presentCandidateProfile(appState, candidate, origin)
                },
            ),
        isValidNpub = { npub -> appState.accountIdHexForMention(npub) != null || isValidPastedNpub(npub) },
        addressLookupFailed = recipientAddressLookupFailed(query, resolution.state),
    )
    val scanScope = rememberCoroutineScope()
    scannerSession?.takeIf { owner.isCurrent() }?.let { token ->
        scannerContent({ if (scannerSession == token) scannerSession = null }) { raw ->
            if (owner.isCurrent() && scannerSession == token) {
                scannerSession = null
                val requestToken = ++scanRequestToken
                applyRecipientQrScan(raw, appState, queryState, scanScope) {
                    owner.isCurrent() && scanRequestToken == requestToken
                }
            }
        }
    }
}

/** Opens [candidate]'s profile sheet without crossing the FFI synchronously on Main. */
private fun presentCandidateProfile(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
    origin: androidx.compose.ui.geometry.Rect?,
) {
    if (candidate.searchProfile != null) {
        if (candidate.npub.isNotBlank()) {
            appState.presentDiscoveredProfile(candidate.npub, candidate.searchProfile, origin = origin)
        } else {
            appState.openAccountProfileWith(candidate.accountIdHex) { npub ->
                appState.presentDiscoveredProfile(npub, candidate.searchProfile, origin = origin)
            }
        }
    } else if (candidate.npub.isNotBlank()) {
        appState.presentProfile(candidate.npub, origin = origin)
    } else {
        appState.presentAccountProfileAsync(candidate.accountIdHex, origin = origin)
    }
}

/**
 * Resolves a scanned group-recipient QR off-main and applies it only while [isCurrent] holds and
 * the user has not edited [queryState] since the scan was accepted.
 */
internal fun applyRecipientQrScan(
    raw: String,
    appState: WhiteNoiseAppState,
    queryState: TextFieldState,
    scope: kotlinx.coroutines.CoroutineScope,
    isCurrent: () -> Boolean = { true },
) {
    val initialQuery = queryState.text.toString()
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val outcome =
            QrScanResult.resolveSuspend(raw, QrScanUseCase.PickRecipient, appState::resolveNostrEntityAccountIdHex)
        if (!isCurrent() || queryState.text.toString() != initialQuery) return@launch
        when (outcome) {
            is QrScanOutcome.FillRecipientQuery -> queryState.replaceRecipientText(outcome.reference)
            is QrScanOutcome.BlockedSensitivePayload -> appState.present(outcome.kind.warningToastRes())
            else -> appState.present(R.string.error_qr_not_valid_npub_or_public_key, copyable = true)
        }
    }
}

internal fun deriveRecipientCandidates(
    chatListItems: List<ChatListItem>,
    activeAccountIdHex: String?,
    displayName: (String) -> String,
    npub: (String) -> String,
): List<RecipientSearch.Candidate> {
    val accumulator = RecipientCandidateAccumulator(activeAccountIdHex)
    chatListItems
        .sortedByDescending { it.latestAt ?: 0uL }
        .forEach(accumulator::absorb)
    return accumulator.toCandidates(displayName, npub)
}

private class RecipientCandidateAccumulator(
    private val active: String?,
) {
    private val activeNormalized = active?.trim()?.lowercase(Locale.ROOT)
    private val order = LinkedHashSet<String>()
    private val inDm = HashSet<String>()
    private val inDmGroupIdByHex = HashMap<String, String>()
    private val groupIdsByHex = HashMap<String, MutableSet<String>>()

    fun absorb(item: ChatListItem) {
        val dm = item.isDm()
        val dmGroupIdHex = item.id.takeIf { dm }
        val groupId = item.id.takeUnless { dm }
        // Group rosters give the members. A DM's roster, though, often holds only
        // the active account — the counterpart isn't an enumerable member — so
        // also take the resolved DM counterpart and the latest message's sender
        // (the recent-sender source) to surface DM partners.
        item.memberSnapshot?.members?.forEach { member ->
            note(member.memberIdHex, dm = dm, dmGroupIdHex = dmGroupIdHex, groupId = groupId)
        }
        note(item.otherMemberAccount, dm = dm, dmGroupIdHex = dmGroupIdHex, groupId = groupId)
        note(item.latest?.sender, dm = dm, dmGroupIdHex = dmGroupIdHex, groupId = groupId)
        note(item.group.welcomerAccountIdHex, dm = dm, dmGroupIdHex = dmGroupIdHex, groupId = groupId)
    }

    fun toCandidates(
        displayName: (String) -> String,
        npub: (String) -> String,
    ): List<RecipientSearch.Candidate> =
        order.map { hex ->
            val source =
                when {
                    hex in inDm -> RecipientSearch.Source.InDm
                    else -> RecipientSearch.Source.InGroups(groupIdsByHex[hex]?.size ?: 0)
                }
            RecipientSearch.Candidate(
                accountIdHex = hex,
                displayName = displayName(hex),
                npub = npub(hex),
                source = source,
                existingDmGroupIdHex = inDmGroupIdByHex[hex]?.takeIf { hex in inDm },
            )
        }

    private fun note(
        rawHex: String?,
        dm: Boolean,
        dmGroupIdHex: String?,
        groupId: String?,
    ) {
        val hex = rawHex?.trim()?.lowercase(Locale.ROOT)
        if (hex.isNullOrEmpty() || hex == activeNormalized) return
        order.add(hex)
        if (dm) {
            inDm.add(hex)
            if (dmGroupIdHex != null) {
                inDmGroupIdByHex.putIfAbsent(hex, dmGroupIdHex)
            }
        }
        if (groupId != null) {
            groupIdsByHex.getOrPut(hex) { LinkedHashSet() }.add(groupId)
        }
    }
}
