package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.inviteMembers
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
    val appState = inputs.appState
    val controller = inputs.controller
    val conversationTitle = inputs.conversationTitle
    val activeMutation by inputs.activeMutationState
    val onBack = inputs.onBack
    val canAdministerMembers = inputs.addMember.canAdministerMembers
    val rosterReady = inputs.addMember.rosterReady
    val activeAccountIdHex = inputs.addMember.activeAccountIdHex
    var showAddMember by inputs.addMember.showAddMemberState
    val addMemberAutoOpened by inputs.addMember.addMemberAutoOpenedState
    val addReviewOpen = inputs.addMember.addReviewOpen
    val addSelection = inputs.addMember.addSelection
    val addAdminSelection = inputs.addMember.addAdminSelection
    val adding = activeMutation?.action == GroupMutationAction.InviteMember
    val inviteProjection =
        largeGroupInviteProjection(
            rosterReady = rosterReady,
            authoritativeMemberIds = controller.members.map { it.memberIdHex },
            activeAccountIdHex = activeAccountIdHex,
            pendingInviteMemberIds = controller.pendingInviteMemberRefs,
            stagedRecipientIds = addSelection.map { it.accountIdHex },
        )

    // When auto-opened from the conversation, leaving returns there (via the details onBack)
    // rather than exposing the details body the user never intended to see.
    fun leaveAddMembers() {
        addReviewOpen.value = false
        if (addMemberAutoOpened) onBack() else showAddMember = false
    }

    /**
     * Submits the currently staged, normalized recipients and leaves the picker as soon as the invitation is
     * accepted. The commit continues in the background behind the group's commit lock while the conversation
     * shows it as pending, so the user can keep chatting. The staged selection stays until the roster shows
     * it, so a failed invitation can be retried from the picker.
     */
    fun submitSelectedInvites(
        selected: List<RecipientSearch.Candidate> = addSelection.toList(),
        selectedAdmins: Set<String> = addAdminSelection.toSet(),
    ) {
        if (!canAdministerMembers || !rosterReady) return
        val refs = selected.map { it.accountIdHex }
        val admins = refs.filter { id -> selectedAdmins.any { it.equals(id, ignoreCase = true) } }
        actions.runMutation(
            action = GroupMutationAction.InviteMember,
            mutation = { controller.inviteMembers(refs, initialAdminRefs = admins) },
            onAccepted = ::leaveAddMembers,
        )
    }

    val reviewAvatar = rememberConversationGroupAvatar(appState, controller)
    inputs.detailsRoute {
        ContactPickerScreen(
            reviewGroup =
                MemberReviewGroup(
                    controller.group.groupIdHex,
                    conversationTitle,
                    reviewAvatar.pictureUrl,
                    reviewAvatar.image,
                    groupAnimation = reviewAvatar.groupAnimation,
                ),
            appState = appState,
            title = stringResource(R.string.add_member),
            selected = addSelection,
            reviewOpen = addReviewOpen,
            onBack = {
                addSelection.clear()
                addAdminSelection.clear()
                leaveAddMembers()
            },
            onConfirm = { submitSelectedInvites() },
            reviewDescription =
                if (inviteProjection?.shouldWarn == true) {
                    stringResource(R.string.large_group_invite_confirm_message)
                } else {
                    null
                },
            confirmIcon = ImageVector.vectorResource(R.drawable.ic_check),
            initialAdminIds = addAdminSelection.toSet(),
            onInitialAdminChange = { member, admin ->
                if (!adding && canAdministerMembers) {
                    addAdminSelection.removeAll { it.equals(member.accountIdHex, ignoreCase = true) }
                    val selected =
                        addSelection.any {
                            it.accountIdHex.equals(member.accountIdHex, ignoreCase = true)
                        }
                    if (admin && selected) {
                        addAdminSelection.add(member.accountIdHex)
                    }
                }
            },
            confirmLabel = stringResource(R.string.add_member),
            // The picker opens optimistically from the seed, but the commit
            // needs the authoritative roster: hold the confirm busy until it
            // lands instead of letting a tap hit the controller's gate silently.
            busy = adding || controller.mutationInFlight || !rosterReady,
            autoSelectResolvedIdentifier = true,
            excludeAccountIdHexes =
                (
                    controller.presentedMembers.map { it.memberIdHex } + controller.pendingInviteMemberRefs
                ).toSet(),
            footer = {
                if (inviteProjection?.shouldWarn == true) {
                    LargeGroupInviteWarningBanner()
                }
            },
        )
    }
}
