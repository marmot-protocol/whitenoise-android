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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.account.startingAccount
import dev.ipf.whitenoise.android.ui.qr.QrScanOutcome
import dev.ipf.whitenoise.android.ui.qr.QrScanResult
import dev.ipf.whitenoise.android.ui.qr.QrScanUseCase
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.qr.warningToastRes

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
                    listOf(RecipientSearch.Candidate(hex, appState.displayName(hex), appState.npub(hex)))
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
                scan = { if (owner.isCurrent()) scannerSession = ++nextScannerSession },
                pasteRejected = {
                    if (owner.isCurrent()) appState.present(R.string.error_invalid_identity_reference)
                },
                retry = { if (owner.isCurrent()) retry++ },
                toggle = ::toggle,
                profile = { candidate, origin ->
                    if (owner.isCurrent()) {
                        if (candidate.searchProfile != null) {
                            appState.presentDiscoveredProfile(
                                candidate.npub,
                                candidate.searchProfile,
                                origin = origin,
                            )
                        } else {
                            appState.presentProfile(candidate.npub, origin = origin)
                        }
                    }
                },
            ),
        isValidNpub = { npub -> appState.accountIdHexForMention(npub) != null },
        addressLookupFailed = recipientAddressLookupFailed(query, resolution.state),
    )
    scannerSession?.takeIf { owner.isCurrent() }?.let { token ->
        scannerContent(
            { if (scannerSession == token) scannerSession = null },
            { raw ->
                if (owner.isCurrent() && scannerSession == token) {
                    scannerSession = null
                    applyRecipientQrScan(raw, appState, queryState)
                }
            },
        )
    }
}

private fun applyRecipientQrScan(
    raw: String,
    appState: WhiteNoiseAppState,
    queryState: TextFieldState,
) {
    when (val outcome = QrScanResult.resolve(raw, QrScanUseCase.PickRecipient, appState::accountIdHexForMention)) {
        is QrScanOutcome.FillRecipientQuery -> queryState.replaceRecipientText(outcome.reference)
        is QrScanOutcome.BlockedSensitivePayload -> appState.present(outcome.kind.warningToastRes())
        else -> appState.present(R.string.error_qr_not_valid_npub_or_public_key, copyable = true)
    }
}

/** Uses the latest identity details, with a shortened key when no search subtitle is supplied. */
private fun groupPickerPerson(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
    subtitle: String? = appState.shortNpub(candidate.accountIdHex).takeIf { it.isNotBlank() },
) = GroupCreationPerson(
    candidate.copy(
        displayName = selectedMemberDisplayName(candidate, appState),
        npub = appState.npubForDisplay(candidate.accountIdHex).ifBlank { candidate.npub },
    ),
    subtitle,
    appState.contactAvatarSource(candidate.accountIdHex)
        ?: ProfileSanitizer.protocolImageUrl(candidate.searchProfile?.picture),
)
