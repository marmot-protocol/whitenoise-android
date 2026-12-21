package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupInvitePlans
import dev.ipf.whitenoise.android.state.invitationInFlight
import dev.ipf.whitenoise.android.state.inviteMembers
import dev.ipf.whitenoise.android.state.submittedMemberLabels
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.common.rememberConversationGroupAvatar

/**
 * The Add members child route of the details screen. Recomposes with the screen, so its state reads keep their
 * timing.
 */
@Suppress("FunctionNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsAddMembersRoute(
    inputs: GroupDetailsSheetInputs,
    actions: GroupDetailsActions,
) {
    val controller = inputs.controller
    val activeMutation by inputs.activeMutationState
    val onBack = inputs.onBack
    val canAdministerMembers = inputs.addMember.canAdministerMembers
    val rosterReady = inputs.addMember.rosterReady
    var showAddMember by inputs.addMember.showAddMemberState
    val addMemberAutoOpened by inputs.addMember.addMemberAutoOpenedState
    val addReviewOpen = inputs.addMember.addReviewOpen
    val addSelection = inputs.addMember.addSelection
    val addAdminSelection = inputs.addMember.addAdminSelection
    val invitePlans = rememberGroupInvitePlans(inputs.appState, controller)
    val inviteProjection = addMembersInviteProjection(inputs, invitePlans)

    // The controller outlives recreation, which resets this screen's own record of the running invitation. Read at
    // use, so a Back in the same frame as Confirm sees the invitation it started.
    fun inviting() = activeMutation?.action == GroupMutationAction.InviteMember || controller.invitationInFlight
    val adding = inviting()

    // Back returns to where the picker was opened from. An accepted invitation always returns to the chat (via the
    // details onBack) so the user can keep talking while it commits. Details then leave composition with the picker
    // still showing, so its body never flashes and the picker cannot reopen by itself.
    // This picker's own exit. A reservation landing after Back, App Lock or recreation removed this picker must not
    // close a details screen opened since; the invitation itself keeps running.
    val exited = rememberPickerExited()

    fun leaveAddMembers(toChat: Boolean = addMemberAutoOpened) {
        exited.value = true
        addReviewOpen.value = false
        if (toChat) onBack() else showAddMember = false
    }

    val reviewGroup = rememberAddMembersReviewGroup(inputs)
    val excludeAccountIdHexes = rememberAddMembersExcludedIds(controller, invitePlans)
    inputs.detailsRoute {
        ContactPickerScreen(
            reviewGroup = reviewGroup,
            appState = inputs.appState,
            title = stringResource(R.string.add_member),
            selected = addSelection,
            reviewOpen = addReviewOpen,
            onBack = {
                // An invitation still in flight retries from this selection if it fails, so keep it until it settles.
                if (!inviting()) inputs.addMember.clearStaged()
                leaveAddMembers()
            },
            onConfirm = {
                if (canAdministerMembers && rosterReady) {
                    actions.submitSelectedInvites(inputs) { if (!exited.value) leaveAddMembers(toChat = true) }
                }
            },
            reviewDescription =
                stringResource(R.string.large_group_invite_confirm_message)
                    .takeIf { inviteProjection?.shouldWarn == true },
            confirmIcon = ImageVector.vectorResource(R.drawable.ic_check),
            initialAdminIds = addAdminSelection.toSet(),
            onInitialAdminChange = { member, admin ->
                if (!inviting() && canAdministerMembers) addAdminSelection.setInitialAdmin(addSelection, member, admin)
            },
            confirmLabel = stringResource(R.string.add_member),
            // The picker opens optimistically from the seed, but the commit
            // needs the authoritative roster: hold the confirm busy until it
            // lands instead of letting a tap hit the controller's gate silently.
            busy = adding || controller.mutationInFlight || !rosterReady,
            // Leaving never interrupts a background invitation, so Back stays available while Confirm waits.
            backEnabled = true,
            autoSelectResolvedIdentifier = true,
            excludeAccountIdHexes = excludeAccountIdHexes,
            footer = { if (inviteProjection?.shouldWarn == true) LargeGroupInviteWarningBanner() },
        )
    }
}

/**
 * Submits the currently staged, normalized recipients and calls [onReserved] to leave the picker once the invitation
 * holds the group's commit lock. Recipients resolve first, and messages sent after the picker closes then commit
 * after the invitation, so the new members can read them. The commit continues in the background while the
 * conversation shows it as pending. The staged selection stays until the roster shows it, so a failed invitation
 * can be retried from the picker.
 */
private fun GroupDetailsActions.submitSelectedInvites(
    inputs: GroupDetailsSheetInputs,
    onReserved: () -> Unit,
) {
    val refs = inputs.addMember.addSelection.map { it.accountIdHex }
    val memberLabels = submittedMemberLabels(inputs.addMember.addSelection)
    val selectedAdmins = inputs.addMember.addAdminSelection.toList()
    val admins = refs.filter { id -> selectedAdmins.any { it.equals(id, ignoreCase = true) } }
    runMutation(
        action = GroupMutationAction.InviteMember,
        mutation = {
            inputs.controller.inviteMembers(
                refs,
                initialAdminRefs = admins,
                memberLabels = memberLabels,
                onCommitReserved = onReserved,
            )
        },
    )
}

/**
 * Memoizes the existing members, pending invitees and people an active invite plan has yet to add, all excluded from
 * the Add members picker. People a finished plan could not add stay selectable so they can be invited again.
 */
@Composable
private fun rememberAddMembersExcludedIds(
    controller: ConversationController,
    plans: GroupInvitePlans?,
): Set<String> {
    val presentedMembers = controller.presentedMembers
    val pendingInviteMemberRefs = controller.pendingInviteMemberRefs
    val planned = plans?.presentation?.activeInviteeIds.orEmpty()
    return remember(presentedMembers, pendingInviteMemberRefs, planned) {
        buildSet(presentedMembers.size + pendingInviteMemberRefs.size + planned.size) {
            presentedMembers.forEach { add(it.memberIdHex) }
            addAll(pendingInviteMemberRefs)
            addAll(planned)
        }
    }
}

/** Set when this picker leaves, whether by its own exit or by leaving composition. */
@Composable
private fun rememberPickerExited(): MutableState<Boolean> {
    val exited = remember { mutableStateOf(false) }
    DisposableEffect(exited) { onDispose { exited.value = true } }
    return exited
}

/** Clears the staged recipients and their Admin choices. */
private fun GroupDetailsAddMemberInputs.clearStaged() {
    addSelection.clear()
    addAdminSelection.clear()
}

/** Pending invitees counted toward the large-group warning: in-flight commits plus active invite-plan invitees. */
internal fun addMembersPendingInviteIds(
    pendingInviteMemberRefs: List<String>,
    plans: GroupInvitePlans?,
): List<String> =
    pendingInviteMemberRefs +
        plans
            ?.presentation
            ?.activeInviteeIds
            .orEmpty()

/** Projects whether inviting the staged recipients makes the group large enough to warn. */
private fun addMembersInviteProjection(
    inputs: GroupDetailsSheetInputs,
    plans: GroupInvitePlans?,
) = largeGroupInviteProjection(
    rosterReady = inputs.addMember.rosterReady,
    authoritativeMemberIds = inputs.controller.members.map { it.memberIdHex },
    activeAccountIdHex = inputs.addMember.activeAccountIdHex,
    pendingInviteMemberIds = addMembersPendingInviteIds(inputs.controller.pendingInviteMemberRefs, plans),
    stagedRecipientIds = inputs.addMember.addSelection.map { it.accountIdHex },
)

/** The group header shown in the Add members review dialog. */
@Composable
private fun rememberAddMembersReviewGroup(inputs: GroupDetailsSheetInputs): MemberReviewGroup {
    val reviewAvatar = rememberConversationGroupAvatar(inputs.appState, inputs.controller)
    val reviewTitle = rememberLiveConversationTitle(inputs.appState, inputs.controller, inputs.groupTitleCopy)
    return MemberReviewGroup(
        inputs.controller.group.groupIdHex,
        reviewTitle,
        reviewAvatar.pictureUrl,
        reviewAvatar.image,
        groupAnimation = reviewAvatar.groupAnimation,
    )
}

/** Marks [member] as an initial admin when [admin] is set and they are still staged; otherwise clears the role. */
private fun MutableList<String>.setInitialAdmin(
    staged: List<RecipientSearch.Candidate>,
    member: RecipientSearch.Candidate,
    admin: Boolean,
) {
    removeAll { it.equals(member.accountIdHex, ignoreCase = true) }
    if (admin && staged.any { it.accountIdHex.equals(member.accountIdHex, ignoreCase = true) }) {
        add(member.accountIdHex)
    }
}
