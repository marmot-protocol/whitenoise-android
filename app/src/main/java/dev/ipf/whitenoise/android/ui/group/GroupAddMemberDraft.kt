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

/**
 * The Add members picker's staged recipients and initial admin roles. The picker closes as soon as an invitation is
 * accepted, so the conversation owns this draft: a failed invitation can be retried with the same choices even after
 * the picker returned to the chat. The draft clears once the authoritative roster shows every staged person and role.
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
    LaunchedEffect(selection.map { it.accountIdHex }) {
        adminSelection.removeAll { admin ->
            selection.none { it.accountIdHex.equals(admin, ignoreCase = true) }
        }
    }
    // Optimistic pending rows do not establish that the invitation succeeded; only the authoritative roster does.
    val applied =
        controller.memberRosterState == GroupRosterLoadState.READY &&
            selection.isNotEmpty() &&
            selection.all { selected ->
                controller.members.any { it.memberIdHex.equals(selected.accountIdHex, ignoreCase = true) }
            } &&
            adminSelection.all { admin ->
                controller.group.admins.any { it.equals(admin, ignoreCase = true) }
            }
    LaunchedEffect(applied, controller.mutationInFlight) {
        if (applied && !controller.mutationInFlight) {
            selection.clear()
            adminSelection.clear()
        }
    }
    return remember(reviewOpen, selection, adminSelection) {
        GroupAddMemberDraft(reviewOpen, selection, adminSelection)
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
