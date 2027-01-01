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
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupInvitePlans
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.avatarColorSeed
import dev.ipf.whitenoise.android.state.inviteMembers
import dev.ipf.whitenoise.android.state.otherGroupMutationInFlight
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
    val onBack = inputs.onBack
    val canAdministerMembers = inputs.addMember.canAdministerMembers
    val rosterReady = inputs.addMember.rosterReady
    var showAddMember by inputs.addMember.showAddMemberState
    val addMemberAutoOpened by inputs.addMember.addMemberAutoOpenedState
    val addReviewOpen = inputs.addMember.draft.reviewOpen
    val addSelection = inputs.addMember.draft.selection
    val addAdminSelection = inputs.addMember.draft.adminSelection
    val invitePlans = rememberGroupInvitePlans(inputs.appState, controller)
    val inviteProjection = addMembersInviteProjection(inputs, invitePlans)

    var submitting by remember { mutableStateOf(false) }
    // Admission may finish after the picker is dismissed. Only its still-mounted owner may navigate.
    val exited = rememberPickerExited()

    fun leaveAddMembers(toChat: Boolean = addMemberAutoOpened) {
        exited.value = true
        addReviewOpen.value = false
        if (toChat) onBack() else showAddMember = false
    }

    val reviewGroup = rememberConversationReviewGroup(inputs.appState, inputs.controller, inputs.groupTitleCopy)
    val excludeAccountIdHexes = rememberAddMembersExcludedIds(controller, invitePlans)
    inputs.detailsRoute {
        ContactPickerScreen(
            reviewGroup = reviewGroup,
            appState = inputs.appState,
            title = stringResource(R.string.add_member),
            selected = addSelection,
            onSelectedProfiles = { inputs.addMember.draft.selectedProfiles.value = it },
            reviewOpen = addReviewOpen,
            onBack = {
                if (!submitting) inputs.addMember.clearStagedExcept(controller.pendingInviteMemberRefs)
                leaveAddMembers()
            },
            onConfirm = {
                if (canAdministerMembers && rosterReady) {
                    actions.submitSelectedInvites(inputs, excludeAccountIdHexes, { submitting = it }) {
                        if (!exited.value) {
                            leaveAddMembers(toChat = false)
                            inputs.addMember.openMembers(addMemberAutoOpened)
                        }
                    }
                }
            },
            reviewDescription =
                stringResource(R.string.large_group_invite_confirm_message)
                    .takeIf { inviteProjection?.shouldWarn == true },
            confirmIcon = ImageVector.vectorResource(R.drawable.ic_check),
            initialAdminIds = addAdminSelection.toSet(),
            onInitialAdminChange = { member, admin ->
                if (!submitting && canAdministerMembers) addAdminSelection.setInitialAdmin(addSelection, member, admin)
            },
            confirmLabel = stringResource(R.string.add_member),
            // The picker opens optimistically from the seed, but the commit
            // needs the authoritative roster: hold the confirm busy until it
            // lands instead of letting a tap hit the controller's gate silently.
            busy = submitting || controller.otherGroupMutationInFlight || !rosterReady,
            // Leaving never interrupts a background invitation, so Back stays available while Confirm waits.
            backEnabled = true,
            autoSelectResolvedIdentifier = true,
            excludeAccountIdHexes = excludeAccountIdHexes,
            footer = { if (inviteProjection?.shouldWarn == true) LargeGroupInviteWarningBanner() },
        )
    }
}

/** Freezes the eligible selection and hands it to the app-owned roster queue. */
private fun GroupDetailsActions.submitSelectedInvites(
    inputs: GroupDetailsSheetInputs,
    excludedIds: Set<String>,
    submitting: (Boolean) -> Unit,
    onAdmitted: () -> Unit,
) {
    val selected =
        inputs.addMember.draft.selection.filter { member ->
            excludedIds.none { it.equals(member.accountIdHex, ignoreCase = true) }
        }
    val refs = selected.map { it.accountIdHex }
    if (refs.isEmpty()) return
    val memberLabels = submittedMemberLabels(selected)
    val selectedAdmins =
        inputs.addMember.draft.adminSelection
            .toList()
    val admins = refs.filter { id -> selectedAdmins.any { it.equals(id, ignoreCase = true) } }
    runMutation(
        action = GroupMutationAction.InviteMember,
        onAccepted = { submitting(true) },
        mutation = {
            try {
                inputs.controller.inviteMembers(
                    refs,
                    initialAdminRefs = admins,
                    memberLabels = memberLabels,
                    onAdmitted = onAdmitted,
                )
            } finally {
                submitting(false)
            }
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
    val members = controller.members
    val pendingInviteMemberRefs = controller.pendingInviteMemberRefs
    val planned = plans?.presentation?.activeInviteeIds.orEmpty()
    return remember(members, pendingInviteMemberRefs, planned) {
        buildSet(members.size + pendingInviteMemberRefs.size + planned.size) {
            members.forEach { add(it.memberIdHex) }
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

/** Back clears this picker while preserving admitted candidates that may need a retry. */
private fun GroupDetailsAddMemberInputs.clearStagedExcept(pending: List<String>) {
    draft.selection.removeAll { member -> pending.none { it.equals(member.accountIdHex, ignoreCase = true) } }
    draft.adminSelection.removeAll { admin -> pending.none { it.equals(admin, ignoreCase = true) } }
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
    stagedRecipientIds =
        inputs.addMember.draft.selection
            .map { it.accountIdHex },
)

/** The chat named in the questions chat details asks, with its title, its picture and its chat row's color. */
@Composable
internal fun rememberConversationReviewGroup(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    groupTitleCopy: GroupTitleCopy,
): MemberReviewGroup {
    val avatar = rememberConversationGroupAvatar(appState, controller)
    return MemberReviewGroup(
        controller.group.groupIdHex,
        rememberLiveConversationTitle(appState, controller, groupTitleCopy),
        avatar.pictureUrl,
        avatar.image,
        groupAnimation = avatar.groupAnimation,
        colorSeed = controller.avatarColorSeed,
        permission = avatar.permission,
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
