package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.defaultDisappearingMessagesSeconds
import dev.ipf.whitenoise.android.ui.settings.SettingsRouteMotion

/** Member references and setup UI belong to one active account/runtime, independent of the parent route. */
@Composable
@Suppress("FunctionNaming") // Compose naming follows the framework convention.
internal fun NewGroupCreationFlow(
    appState: WhiteNoiseAppState,
    onCreateCompletedOpen: (ChatListItem, Long) -> Unit,
    onClose: () -> Unit,
    onCreateSubmitted: () -> Long,
    onCreateFlowSuperseded: () -> Unit,
    initialMembers: List<RecipientSearch.Candidate>,
    onLeaveWhileCreating: () -> Unit,
) {
    if (appState.signOutInProgress || appState.wipeInProgress) return
    key(appState.activeAccountRef, appState.runtimeGeneration) {
        NewGroupAccountFlow(
            appState,
            onCreateCompletedOpen,
            onClose,
            onCreateSubmitted,
            onCreateFlowSuperseded,
            initialMembers,
            onLeaveWhileCreating,
        )
    }
}

/** A temporary setup Back retains the authored draft and selection; permanent departure consumes callbacks. */
@Composable
@Suppress("FunctionNaming", "CyclomaticComplexMethod", "LongMethod") // Compose naming follows the framework convention.
// The account fence and both setup/picker callbacks share one draft and selection lifetime.
private fun NewGroupAccountFlow(
    appState: WhiteNoiseAppState,
    onCreateCompletedOpen: (ChatListItem, Long) -> Unit,
    onClose: () -> Unit,
    onCreateSubmitted: () -> Long,
    onCreateFlowSuperseded: () -> Unit,
    initialMembers: List<RecipientSearch.Candidate>,
    onLeaveWhileCreating: () -> Unit,
) {
    val account = appState.activeAccountRef
    val runtime = remember { appState.runtimeGeneration }
    var active by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { active = false } }

    /** True while the flow still belongs to the account and runtime that started it. */
    fun current() = active && appState.ownsRecipientPicker(account, runtime)
    val activeHex = appState.accountHexForRef(account)
    val (selected, suggestions) = rememberNewGroupPickerInputs(appState, activeHex, initialMembers)
    val draft =
        rememberNewGroupDraft(
            initialRetentionSeconds = appState.defaultDisappearingMessagesSeconds(account),
            activeAccountIdHex = activeHex,
        )
    val preparedImage = rememberNewGroupPreparedImageController(appState, account, ::current)
    var setupOpen by rememberSaveable { mutableStateOf(false) }

    /** Marks the flow inactive and hands over to the caller through [exit]. */
    fun closeFlow(exit: () -> Unit = onClose) {
        active = false
        exit()
    }
    SettingsRouteMotion(
        target = setupOpen,
        depth = if (setupOpen) 1 else 0,
        ownerKey = account to runtime,
        cardMorph = true,
    ) { visibleSetup ->
        if (visibleSetup) {
            NewGroupSetupScreen(
                appState = appState,
                members = selected,
                draft = draft,
                preparedImage = preparedImage,
                suggestionPictures = suggestions.selectedPictures,
                onRemoveMember = { removeUnacceptedGroupMember(current(), draft, selected, it) },
                onBack = {
                    handleNewGroupSetupBack(
                        current = current(),
                        retryGroupIdHex = draft.retryGroupIdHex,
                        onCreateFlowSuperseded = onCreateFlowSuperseded,
                        onCloseFlow = { closeFlow() },
                        onReturnToPicker = { setupOpen = false },
                    )
                },
                onCreateCompletedOpen = { item, token ->
                    if (current()) closeFlow { onCreateCompletedOpen(item, token) }
                },
                onCreateSubmitted = onCreateSubmitted,
                onLeaveWhileCreating = { if (current()) closeFlow(onLeaveWhileCreating) },
            )
        } else {
            NewGroupRecipientPickerScreen(
                appState = appState,
                selected = selected,
                suggestions = suggestions,
                onBack = { if (current()) closeFlow() },
                onConfirm = { if (current()) setupOpen = true },
                onMemberRemoved = { if (current()) draft.removeInitialAdmin(it) },
            )
        }
    }
}

/** Keeps a New group selection and the last public claims shown for its selected people. */
@Composable
private fun rememberNewGroupPickerInputs(
    appState: WhiteNoiseAppState,
    activeHex: String?,
    initialMembers: List<RecipientSearch.Candidate>,
): Pair<SnapshotStateList<RecipientSearch.Candidate>, RecipientSuggestions> {
    val selectedProfiles =
        remember(appState.activeAccountRef, appState.runtimeGeneration) {
            mutableStateOf(emptyMap<String, UserProfileMetadataFfi>())
        }
    val selected =
        rememberSaveable(saver = recipientSelectionSaver { selectedProfiles.value }) {
            initialGroupMemberSelection(initialMembers, activeHex)
        }
    val selectedIds = remember(selected.toList()) { selected.mapTo(mutableSetOf()) { it.accountIdHex } }
    val pickerAccountHex = activeHex ?: appState.activeAccount?.accountIdHex
    val suggestions =
        rememberRecipientSuggestions(appState, pickerAccountHex, selectedIds, selected) { selectedProfiles.value = it }
    return selected to suggestions
}

/** Seeds the mutable selection list while excluding the active creator. */
private fun initialGroupMemberSelection(
    initialMembers: List<RecipientSearch.Candidate>,
    activeHex: String?,
): SnapshotStateList<RecipientSearch.Candidate> =
    mutableStateListOf<RecipientSearch.Candidate>().apply {
        addAll(
            if (activeHex == null) {
                initialMembers
            } else {
                initialMembers.filterNot { canonicalMemberHex(it.accountIdHex) == activeHex }
            },
        )
    }

/** Closes the flow after a committed canonical retry or returns to recipient selection otherwise. */
private fun handleNewGroupSetupBack(
    current: Boolean,
    retryGroupIdHex: String?,
    onCreateFlowSuperseded: () -> Unit,
    onCloseFlow: () -> Unit,
    onReturnToPicker: () -> Unit,
) {
    if (!current) return
    onCreateFlowSuperseded()
    if (retryGroupIdHex != null) onCloseFlow() else onReturnToPicker()
}

/** Edits only a still-owned, unaccepted founding roster; accepted native membership is immutable here. */
private fun removeUnacceptedGroupMember(
    current: Boolean,
    draft: NewGroupDraft,
    selected: MutableList<RecipientSearch.Candidate>,
    accountId: String,
) {
    if (current && draft.retryGroupIdHex == null) {
        val key = canonicalMemberHex(accountId)
        selected.removeAll { canonicalMemberHex(it.accountIdHex) == key }
        draft.removeInitialAdmin(accountId)
    }
}

internal enum class NewGroupCreateStage {
    Creating,
}
