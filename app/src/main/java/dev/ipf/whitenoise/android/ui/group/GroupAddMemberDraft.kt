package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.planMemberKey

/**
 * The Add members picker's staged recipients and initial admin roles. The picker closes as soon as an invitation is
 * accepted, so the conversation owns this draft: a failed invitation can be retried with the same choices even after
 * the picker returned to the chat. People leave the draft once the authoritative roster shows them.
 */
@Stable
internal class GroupAddMemberDraft(
    val reviewOpen: MutableState<Boolean>,
    val selection: SnapshotStateList<RecipientSearch.Candidate>,
    val adminSelection: SnapshotStateList<String>,
)

/** Remembers the draft for [controller]'s group and [accountRef], surviving recreation. */
@Composable
internal fun rememberGroupAddMemberDraft(
    controller: ConversationController,
    accountRef: String?,
): GroupAddMemberDraft {
    val groupIdHex = controller.group.groupIdHex
    // Saved with the staged selection so an open invite review survives recreation alongside it.
    val reviewOpen = rememberSaveable(groupIdHex, accountRef) { mutableStateOf(false) }
    val selection =
        rememberSaveable(groupIdHex, accountRef, saver = AddMemberSelectionSaver) {
            mutableStateListOf<RecipientSearch.Candidate>()
        }
    val adminSelection =
        rememberSaveable(groupIdHex, accountRef, saver = InitialAdminSelectionSaver) {
            mutableStateListOf<String>()
        }
    GroupAddMemberDraftReconciler(controller, selection, adminSelection)
    return remember(reviewOpen, selection, adminSelection) {
        GroupAddMemberDraft(reviewOpen, selection, adminSelection)
    }
}

/**
 * Keeps the admin roles within the staged selection and drops people the roster shows as joined. A separate scope, so
 * roster and mutation updates recompose only this, not the conversation that holds the draft.
 */
@Suppress("FunctionNaming")
@Composable
private fun GroupAddMemberDraftReconciler(
    controller: ConversationController,
    selection: SnapshotStateList<RecipientSearch.Candidate>,
    adminSelection: SnapshotStateList<String>,
) {
    LaunchedEffect(selection.map { it.accountIdHex }) {
        adminSelection.removeAll { admin ->
            selection.none { it.accountIdHex.equals(admin, ignoreCase = true) }
        }
    }
    // Only the authoritative roster and active invite plans show who is settled; optimistic pending rows do not. A
    // partial success drops the people who joined or are queued in a plan and keeps the rest staged for a retry.
    val rosterReady = controller.memberRosterState == GroupRosterLoadState.READY
    val activePlanInvitees =
        controller.invitePlans
            ?.presentation
            ?.activeInviteeIds
            .orEmpty()
    LaunchedEffect(rosterReady, controller.members, activePlanInvitees, controller.mutationInFlight) {
        if (!rosterReady || controller.mutationInFlight) return@LaunchedEffect
        val joined =
            selection.filter { selected ->
                planMemberKey(selected.accountIdHex) in activePlanInvitees ||
                    controller.members.any { it.memberIdHex.equals(selected.accountIdHex, ignoreCase = true) }
            }
        if (joined.isEmpty()) return@LaunchedEffect
        selection.removeAll(joined)
        adminSelection.removeAll { admin -> joined.any { it.accountIdHex.equals(admin, ignoreCase = true) } }
    }
}

/** Save just the stable picker fields needed to restore an in-progress Add Members selection. */
internal val AddMemberSelectionSaver =
    listSaver<SnapshotStateList<RecipientSearch.Candidate>, String>(
        save = { selected ->
            selected.flatMap { candidate ->
                listOf(candidate.accountIdHex, candidate.displayName, candidate.npub)
            }
        },
        restore = { saved ->
            saved
                .chunked(3)
                .mapNotNull { fields ->
                    fields.takeIf { it.size == 3 }?.let {
                        RecipientSearch.Candidate(
                            accountIdHex = it[0],
                            displayName = it[1],
                            npub = it[2],
                        )
                    }
                }.toMutableStateList()
        },
    )

private val InitialAdminSelectionSaver =
    listSaver<SnapshotStateList<String>, String>(save = { it.toList() }, restore = { it.toMutableStateList() })
