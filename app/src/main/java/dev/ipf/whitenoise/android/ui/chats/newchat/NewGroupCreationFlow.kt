package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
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
) {
    val account = appState.activeAccountRef
    val runtime = remember { appState.runtimeGeneration }
    var active by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { active = false } }

    /** True while the flow still belongs to the account and runtime that started it. */
    fun current() =
        active &&
            account != null &&
            appState.activeAccountRef == account &&
            appState.runtimeGeneration == runtime &&
            !appState.signOutInProgress &&
            !appState.wipeInProgress
    val selected =
        rememberSaveable(saver = GroupMemberSelectionSaver) {
            mutableStateListOf<RecipientSearch.Candidate>().apply { addAll(initialMembers) }
        }
    val draft =
        rememberNewGroupDraft(
            initialRetentionSeconds = appState.defaultDisappearingMessagesSeconds(account),
        )
    val preparedImage = rememberNewGroupPreparedImageController(appState, account, ::current)
    var setupOpen by rememberSaveable { mutableStateOf(false) }

    /** Marks the flow inactive and notifies the caller to close it. */
    fun closeFlow() {
        active = false
        onClose()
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
                onRemoveMember = { accountId ->
                    removeUnacceptedGroupMember(current(), draft.retryGroupIdHex, selected, accountId)
                },
                onBack = {
                    handleNewGroupSetupBack(
                        current = current(),
                        retryGroupIdHex = draft.retryGroupIdHex,
                        onCreateFlowSuperseded = onCreateFlowSuperseded,
                        onCloseFlow = ::closeFlow,
                        onReturnToPicker = { setupOpen = false },
                    )
                },
                onCreateCompletedOpen = { item, token ->
                    if (current()) {
                        active = false
                        onCreateCompletedOpen(item, token)
                    }
                },
                onCreateSubmitted = onCreateSubmitted,
            )
        } else {
            NewGroupRecipientPickerScreen(
                appState = appState,
                selected = selected,
                onBack = { if (current()) closeFlow() },
                onConfirm = { if (current()) setupOpen = true },
            )
        }
    }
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
    canonicalGroupId: String?,
    selected: MutableList<RecipientSearch.Candidate>,
    accountId: String,
) {
    if (current && canonicalGroupId == null) {
        selected.removeAll { it.accountIdHex == accountId }
    }
}

/** Saves chosen public references and display fallbacks only; native discovery metadata is not persisted. */
private val GroupMemberSelectionSaver =
    listSaver<SnapshotStateList<RecipientSearch.Candidate>, String>(
        save = { members -> members.flatMap { listOf(it.accountIdHex, it.displayName, it.npub) } },
        restore = { values ->
            mutableStateListOf<RecipientSearch.Candidate>().apply {
                values.chunked(3).filter { it.size == 3 }.forEach {
                    add(RecipientSearch.Candidate(it[0], it[1], it[2]))
                }
            }
        },
    )

internal enum class NewGroupCreateStage {
    Creating,
}
