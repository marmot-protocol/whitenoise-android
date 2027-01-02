package dev.ipf.whitenoise.android.ui.share

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.BlockListMirror
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargetMembersRevision
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.forwardTargetsError
import dev.ipf.whitenoise.android.state.forwardTargetsLoading
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.hasBlockListSource
import dev.ipf.whitenoise.android.state.loadAccountWideForwardTargets
import dev.ipf.whitenoise.android.state.mergeForwardTargets
import dev.ipf.whitenoise.android.state.missingRetainedForwardTargetMemberGroupIds
import dev.ipf.whitenoise.android.state.openBlockListSubscription
import dev.ipf.whitenoise.android.state.retryForwardTargets

internal data class ShareChatPickerDataSource(
    val controller: ChatsController?,
    val targets: List<ChatListItem>,
    val isLoading: Boolean,
    val targetsComplete: Boolean,
    val error: ErrorPresentation?,
    val memberSnapshotsRevision: Long,
    // Observe projection publication even while the visible chat list is frozen.
    val targetsRevision: Long,
    val retryLoad: () -> Unit,
)

internal data class ShareChatPickerSelectionState(
    val selectedAccountRefState: MutableState<String?>,
    val selectedAccountRef: String?,
    val queryState: MutableState<String>,
    val selectedState: MutableState<ArrayList<String>>,
    val searchFocusedState: MutableState<Boolean>,
    val accountSelectorOpenState: MutableState<Boolean>,
)

@Composable
internal fun rememberShareChatPickerSelectionState(
    accounts: List<AccountSummaryFfi>,
    activeAccountRef: String?,
    requestId: String,
    payload: SharePayload,
): ShareChatPickerSelectionState {
    val initialAccountRef =
        activeAccountRef?.takeIf { active -> accounts.any { it.label == active } }
            ?: accounts.firstOrNull()?.label
    val selectedAccountRefState =
        rememberSaveable(requestId, payload) {
            mutableStateOf(initialAccountRef)
        }
    val selectedAccountRef =
        selectedAccountRefState.value.takeIf { selected -> accounts.any { it.label == selected } }
            ?: initialAccountRef
    val selectedState = rememberSaveable(requestId, payload) { mutableStateOf(arrayListOf<String>()) }
    LaunchedEffect(selectedAccountRef, selectedAccountRefState.value) {
        if (selectedAccountRefState.value != selectedAccountRef) {
            selectedAccountRefState.value = selectedAccountRef
            selectedState.value = arrayListOf()
        }
    }
    return ShareChatPickerSelectionState(
        selectedAccountRefState = selectedAccountRefState,
        selectedAccountRef = selectedAccountRef,
        queryState = rememberSaveable(requestId, payload) { mutableStateOf("") },
        selectedState = selectedState,
        searchFocusedState = remember(requestId, payload) { mutableStateOf(false) },
        accountSelectorOpenState = remember(requestId, payload) { mutableStateOf(false) },
    )
}

/**
 * The picker's target source for [selectedAccountRef]: the active account's controller, or a picker-owned
 * controller bound to another account, each merged with the one account-wide read behind the open picker.
 */
@Composable
internal fun rememberShareChatPickerDataSource(
    appState: WhiteNoiseAppState,
    selectedAccountRef: String?,
    controllerFactory: (WhiteNoiseAppState) -> ChatsController,
    controllerBinder: suspend (ChatsController, String) -> Unit,
): ShareChatPickerDataSource {
    val accountController =
        rememberDestinationAccountController(appState, selectedAccountRef, controllerFactory, controllerBinder)
    val retryRevision = remember(appState, selectedAccountRef) { mutableStateOf(0) }
    val hasBlockListSource = appState.hasBlockListSource()
    val destinationBlocks =
        if (accountController != null && selectedAccountRef != null) {
            rememberDestinationBlockListMirror(appState, selectedAccountRef, hasBlockListSource, retryRevision.value)
        } else {
            null
        }
    val accountWideTargets =
        rememberAccountWideForwardTargets(appState, accountController, selectedAccountRef, retryRevision.value)
    val retryAccountController =
        remember(accountController, retryRevision) {
            {
                retryRevision.value += 1
                accountController?.retryLoad()
                Unit
            }
        }
    val retryActiveTargets =
        remember(appState, retryRevision) {
            {
                retryRevision.value += 1
                appState.retryForwardTargets()
            }
        }
    return when {
        selectedAccountRef == null -> EMPTY_SHARE_CHAT_PICKER_DATA_SOURCE
        accountController != null && destinationBlocks != null -> {
            val ready = !hasBlockListSource || destinationBlocks.isReadyFor(selectedAccountRef)
            val targets =
                rememberDestinationMergedTargets(
                    accountController,
                    accountWideTargets,
                    destinationBlocks,
                    ready,
                )
            buildDestinationAccountDataSource(
                accountController,
                accountWideTargets,
                targets,
                ready,
                retryAccountController,
            )
        }
        else ->
            ShareChatPickerDataSource(
                controller = null,
                targets = rememberActiveMergedTargets(appState, accountWideTargets),
                isLoading = !accountWideTargets.ownsSelectedAccount || appState.forwardTargetsLoading,
                targetsComplete = accountWideTargets.isComplete,
                error = appState.forwardTargetsError.takeIf { accountWideTargets.ownsSelectedAccount },
                memberSnapshotsRevision = appState.forwardTargetMembersRevision,
                targetsRevision = appState.forwardTargetsRevision,
                retryLoad = retryActiveTargets,
            )
    }
}

/** Remembers and binds a picker-owned [ChatsController] when targeting a non-active account. */
@Composable
private fun rememberDestinationAccountController(
    appState: WhiteNoiseAppState,
    selectedAccountRef: String?,
    controllerFactory: (WhiteNoiseAppState) -> ChatsController,
    controllerBinder: suspend (ChatsController, String) -> Unit,
): ChatsController? {
    val accountController =
        if (selectedAccountRef != null && selectedAccountRef != appState.activeAccountRef) {
            remember(appState, selectedAccountRef) { controllerFactory(appState) }
        } else {
            null
        }
    DisposableEffect(accountController) {
        accountController?.let { appState.attachedChatList.answering.showInPicker(it, shown = true) }
        onDispose {
            accountController?.let {
                appState.attachedChatList.answering.showInPicker(it, shown = false)
                it.onCleared()
            }
        }
    }
    LaunchedEffect(accountController, selectedAccountRef) {
        if (accountController != null && selectedAccountRef != null) {
            controllerBinder(accountController, selectedAccountRef)
        }
    }
    return accountController
}

private val EMPTY_SHARE_CHAT_PICKER_DATA_SOURCE =
    ShareChatPickerDataSource(
        controller = null,
        targets = emptyList(),
        isLoading = false,
        targetsComplete = true,
        error = null,
        memberSnapshotsRevision = 0L,
        targetsRevision = 0L,
        retryLoad = {},
    )

/** Memoizes merged retained and account-wide forward targets for a non-active destination account. */
@Composable
private fun rememberDestinationMergedTargets(
    accountController: ChatsController,
    accountWideTargets: AccountWidePickerTargets,
    destinationBlocks: BlockListMirror,
    destinationBlocksReady: Boolean,
): List<ChatListItem> =
    remember(
        accountController,
        accountWideTargets,
        destinationBlocks,
        destinationBlocksReady,
        destinationBlocks.accountRef,
        destinationBlocks.revision,
        destinationBlocks.available,
        accountController.items,
        accountController.archivedItems,
        accountController.memberSnapshotsRevision,
        accountController.forwardTargetsRevision,
    ) {
        if (destinationBlocksReady) {
            accountWideTargets.mergeRetained(accountController.forwardTargets(destinationBlocks), destinationBlocks)
        } else {
            emptyList()
        }
    }

/** Memoizes merged retained and account-wide forward targets for the active account. */
@Composable
private fun rememberActiveMergedTargets(
    appState: WhiteNoiseAppState,
    accountWideTargets: AccountWidePickerTargets,
): List<ChatListItem> {
    val blocks = appState.runtimeMirrors.blocks
    return remember(
        appState,
        accountWideTargets,
        blocks,
        blocks.accountRef,
        blocks.revision,
        blocks.available,
        appState.chatListItems,
        appState.archivedChatListItems,
        appState.forwardTargetMembersRevision,
        appState.forwardTargetsRevision,
        appState.activeAccount?.accountIdHex,
    ) {
        accountWideTargets.mergeRetained(appState.forwardTargets(), blocks)
    }
}

private fun BlockListMirror.isReadyFor(account: String) = accountRef == account && (revision != null || !available)

/** Builds a stable [ShareChatPickerDataSource] snapshot for a non-active destination account. */
private fun buildDestinationAccountDataSource(
    accountController: ChatsController,
    accountWideTargets: AccountWidePickerTargets,
    targets: List<ChatListItem>,
    destinationBlocksReady: Boolean,
    onRetry: () -> Unit,
): ShareChatPickerDataSource {
    val loading = !accountWideTargets.ownsSelectedAccount || !destinationBlocksReady || accountController.isLoading
    return ShareChatPickerDataSource(
        controller = accountController,
        targets = targets,
        isLoading = loading,
        targetsComplete = accountWideTargets.isComplete && destinationBlocksReady,
        error = accountController.error.takeIf { accountWideTargets.ownsSelectedAccount },
        memberSnapshotsRevision = accountController.memberSnapshotsRevision,
        targetsRevision = accountController.forwardTargetsRevision,
        retryLoad = onRetry,
    )
}

/** Loads block-list state for a non-active destination profile while the picker stays open on it (#5131). */
@Composable
private fun rememberDestinationBlockListMirror(
    appState: WhiteNoiseAppState,
    selectedAccountRef: String,
    hasBlockListSource: Boolean,
    retryRevision: Int,
): BlockListMirror {
    val mirror = remember(appState, selectedAccountRef) { BlockListMirror() }
    DisposableEffect(mirror) {
        onDispose { mirror.stop() }
    }
    LaunchedEffect(mirror, appState, selectedAccountRef, hasBlockListSource, retryRevision) {
        if (hasBlockListSource) {
            mirror.bind(selectedAccountRef, open = appState::openBlockListSubscription)
        }
    }
    return mirror
}

/**
 * The one account-wide MDK read behind an open picker (#2618): chats beyond the retained window for
 * [selectedAccountRef], with explicit completeness. Retry retains the same account's already presented rows
 * until a successful replacement arrives. The read is keyed to the account
 * the source controller is actually bound to, so switching accounts cancels it and a late result for the
 * previous account is never merged into the next one; the controller rejects a result whose binding
 * changed while the read ran.
 */
@Composable
private fun rememberAccountWideForwardTargets(
    appState: WhiteNoiseAppState,
    accountController: ChatsController?,
    selectedAccountRef: String?,
    retryRevision: Int,
): AccountWidePickerTargets {
    // The controller has no account to read for until its bind has started, which is when it publishes
    // boundAccountRef; the merge prefers retained rows, so reading before the first window frame is safe.
    val sourceController = accountController ?: appState.groupPresentationChatsController
    val membershipRevision = sourceController?.materializedGroupsRevision ?: 0L
    val runtime = appState.runtimeGeneration
    val boundAccountRef = sourceController?.boundAccountRef
    val ownsSelectedAccount =
        selectedAccountRef != null &&
            boundAccountRef == selectedAccountRef &&
            sourceController?.accountRef == selectedAccountRef
    val targets =
        remember(appState, sourceController, selectedAccountRef, boundAccountRef, runtime) {
            mutableStateOf(AccountWidePickerTargets())
        }
    LaunchedEffect(sourceController, selectedAccountRef, boundAccountRef, membershipRevision, retryRevision, runtime) {
        if (!ownsSelectedAccount) return@LaunchedEffect
        targets.value = targets.value.copy(complete = false)
        // A bound controller is authoritative for its account: a null read must not fall back to the active
        // account's rows, which would list another account's chats under this selection.
        val loaded = sourceController?.loadAccountWideForwardTargets()
        targets.value = AccountWidePickerTargets(loaded ?: targets.value.snapshot, loaded != null)
    }
    val revision = accountController?.memberSnapshotsRevision ?: appState.forwardTargetMembersRevision
    val targetRevision = accountController?.forwardTargetsRevision ?: appState.forwardTargetsRevision
    val snapshot = targets.value.snapshot?.takeIf { ownsSelectedAccount }
    val missingMembers =
        remember(snapshot, revision, targetRevision, membershipRevision) {
            snapshot?.missingMemberGroupIds().orEmpty()
        }
    LaunchedEffect(snapshot, missingMembers, retryRevision) {
        snapshot?.resolveMembers(missingMembers)
    }
    val retainedOwner = sourceController?.takeIf { ownsSelectedAccount }
    val missingRetainedMembers =
        remember(retainedOwner, revision, targetRevision, membershipRevision) {
            retainedOwner?.missingRetainedForwardTargetMemberGroupIds().orEmpty()
        }
    LaunchedEffect(retainedOwner, missingRetainedMembers, retryRevision) {
        if (missingRetainedMembers.isNotEmpty()) retainedOwner?.requestMemberSnapshots(missingRetainedMembers)
    }
    return targets.value.copy(ownsSelectedAccount = ownsSelectedAccount)
}

/** Transient picker projection and whether its latest account-wide read completed successfully. */
private data class AccountWidePickerTargets(
    val snapshot: AccountWideForwardTargets? = null,
    val complete: Boolean = false,
    val ownsSelectedAccount: Boolean = false,
) {
    /** Membership changes invalidate completeness synchronously, before the replacement read starts. */
    val isComplete: Boolean get() = ownsSelectedAccount && complete && snapshot?.hasCurrentMembership == true

    /** An old attached controller cannot expose even its retained rows under a newly selected account. */
    fun mergeRetained(
        retained: List<ChatListItem>,
        blocks: BlockListMirror,
    ): List<ChatListItem> =
        if (ownsSelectedAccount) {
            mergeForwardTargets(retained, items(blocks))
        } else {
            emptyList()
        }

    /** Reprojects the native snapshot after observed member and target revisions, without another row read. */
    fun items(blocks: BlockListMirror): List<ChatListItem>? = snapshot?.items(blocks)
}
