package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.forgetGroupLocal
import dev.ipf.whitenoise.android.state.leaveGroup
import dev.ipf.whitenoise.android.state.removeMember
import dev.ipf.whitenoise.android.state.stepDownAsAdmin
import dev.ipf.whitenoise.android.state.transferAdmin
import java.util.Locale

/**
 * The transfer-admin picker, the pending member or leave confirmation and the abandonment review, in the order the
 * details screen composes them. Recomposes with the screen, so its state reads keep their timing.
 */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
@NonRestartableComposable
internal fun GroupDetailsReviewDialogs(
    inputs: GroupDetailsSheetInputs,
    actions: GroupDetailsActions,
) {
    val appState = inputs.appState
    val controller = inputs.controller
    val isDm = inputs.isDm
    val onLeft = inputs.onLeft
    val activeMutation by inputs.activeMutationState
    var showTransferAdmin by inputs.review.showTransferAdminState
    var transferThenLeaveName by inputs.review.transferThenLeaveNameState
    val pendingReview = inputs.review.pendingReview
    var pendingConfirm by pendingReview
    val reviewRuntime = inputs.review.reviewRuntime
    val actingMemberHex = inputs.review.actingMemberHex
    val reviewIdentity = inputs.review.reviewIdentity
    val mutationsBlocked = inputs.review.mutationsBlocked
    val mutationOwnerCurrent = inputs.review.mutationOwnerCurrent
    val abandonment = inputs.review.abandonment
    if (showTransferAdmin) {
        TransferAdminSheet(
            controller = controller,
            appState = appState,
            busy = activeMutation != null || controller.mutationInFlight,
            onPick = { member ->
                showTransferAdmin = false
                val leaveName = transferThenLeaveName
                transferThenLeaveName = null
                pendingConfirm =
                    if (leaveName != null) {
                        DetailsConfirm.LeaveSoleAdminTransfer(leaveName, member)
                    } else {
                        DetailsConfirm.TransferAdmin(member)
                    }
            },
            onDismiss = {
                showTransferAdmin = false
                transferThenLeaveName = null
            },
        )
    }

    pendingConfirm?.let { confirm ->
        val memberIds = controller.members.map { it.memberIdHex.lowercase(Locale.ROOT) }.toSet()
        val adminIds =
            controller.group.admins
                .map { it.lowercase(Locale.ROOT) }
                .toSet()
        val reviewTicket = pendingReview.ticket
        val reviewedRoster = remember(reviewTicket) { memberIds to adminIds }
        val administration =
            confirm is DetailsConfirm.RemoveMember ||
                confirm is DetailsConfirm.TransferAdmin ||
                confirm is DetailsConfirm.StepDownAdmin ||
                confirm == DetailsConfirm.StepDownSoleAdmin ||
                confirm is DetailsConfirm.LeaveSoleAdminTransfer
        val departureHandover = confirm is DetailsConfirm.LeaveSoleAdminTransfer
        val currentReview =
            controller.boundAccountRef == appState.activeAccountRef &&
                reviewRuntime == appState.runtimeGeneration &&
                reviewedRoster == (memberIds to adminIds) &&
                controller.isSelfMember &&
                (!administration || controller.canClaimAdministrationReview(allowDmDeparture = departureHandover))
        LaunchedEffect(currentReview, reviewTicket) {
            if (!currentReview && pendingReview.ticket === reviewTicket) pendingConfirm = null
        }

        /** Claims the pending review only while its ticket, account, runtime and roster still match. */
        fun claimReview(): Boolean {
            val liveMembers = controller.members.map { it.memberIdHex.lowercase(Locale.ROOT) }.toSet()
            val liveAdmins =
                controller.group.admins
                    .map { it.lowercase(Locale.ROOT) }
                    .toSet()
            val claimed =
                when {
                    pendingReview.ticket !== reviewTicket || pendingConfirm == null -> false
                    controller.boundAccountRef != appState.activeAccountRef -> false
                    reviewRuntime != appState.runtimeGeneration -> false
                    reviewedRoster != (liveMembers to liveAdmins) || !controller.isSelfMember -> false
                    administration &&
                        !controller.canClaimAdministrationReview(allowDmDeparture = departureHandover) -> false
                    activeMutation != null || controller.mutationInFlight -> false
                    appState.signOutInProgress || appState.wipeInProgress -> false
                    else -> {
                        pendingConfirm = null
                        true
                    }
                }
            if (!claimed && pendingReview.ticket === reviewTicket) pendingConfirm = null
            return claimed
        }

        val kind =
            when (confirm) {
                is DetailsConfirm.RemoveMember -> GroupDetailsConfirmationKind.RemoveMember
                is DetailsConfirm.TransferAdmin -> GroupDetailsConfirmationKind.TransferAdmin
                is DetailsConfirm.StepDownAdmin -> GroupDetailsConfirmationKind.StepDown
                DetailsConfirm.StepDownSoleAdmin -> GroupDetailsConfirmationKind.StepDownSoleAdmin
                is DetailsConfirm.Leave -> GroupDetailsConfirmationKind.Leave
                is DetailsConfirm.LeaveSoleMember -> GroupDetailsConfirmationKind.LeaveSoleMember
                is DetailsConfirm.LeaveSoleAdmin -> GroupDetailsConfirmationKind.BlockedLeave
                is DetailsConfirm.LeaveSoleAdminTransfer -> GroupDetailsConfirmationKind.TransferThenLeave
            }
        val recipientHex =
            when (confirm) {
                is DetailsConfirm.RemoveMember -> confirm.member.memberIdHex
                is DetailsConfirm.TransferAdmin -> confirm.member.memberIdHex
                is DetailsConfirm.LeaveSoleAdminTransfer -> confirm.newAdmin.memberIdHex
                else -> null
            }
        val memberHex = groupActionMemberHex(kind, actingMemberHex, recipientHex)
        val identity: (@Composable () -> Unit)? =
            if (memberHex == null) null else ({ reviewIdentity(memberHex) })
        when (confirm) {
            is DetailsConfirm.RemoveMember ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.RemoveMember(
                            memberName = controller.memberDisplayName(confirm.member),
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                actions.runMutation(
                                    action = GroupMutationAction.RemoveMember,
                                    mutation = { controller.removeMember(confirm.member) },
                                    target = confirm.member.memberIdHex,
                                )
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            is DetailsConfirm.TransferAdmin ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.TransferAdmin(
                            memberName = controller.memberDisplayName(confirm.member),
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                actions.runMutation(
                                    action = GroupMutationAction.TransferAdmin,
                                    mutation = { controller.transferAdmin(confirm.member) },
                                    target = confirm.member.memberIdHex,
                                )
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            is DetailsConfirm.StepDownAdmin ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.StepDown(
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                actions.runMutation(
                                    action = GroupMutationAction.SelfDemoteAdmin,
                                    mutation = { controller.stepDownAsAdmin() },
                                    target = confirm.member.memberIdHex,
                                )
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            DetailsConfirm.StepDownSoleAdmin ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.StepDownSoleAdmin(
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                showTransferAdmin = true
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            is DetailsConfirm.Leave ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.Leave(
                            groupName = confirm.groupName,
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                // Process-lifetime scope so a swipe-dismiss mid-leave doesn't
                                // kill the toast/refresh; onDismiss + onLeft are safe Compose
                                // state writes from Main.immediate.
                                actions.runMutation(
                                    action = GroupMutationAction.Leave,
                                    mutation = { controller.leaveGroup(displayName = confirm.groupName) },
                                    onSuccess = {
                                        onLeft()
                                    },
                                )
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            // A sole member dissolves the group instead of choosing an impossible successor.
            is DetailsConfirm.LeaveSoleMember ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.LeaveSoleMember(
                            groupName = confirm.groupName,
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                actions.runMutation(
                                    action = GroupMutationAction.Leave,
                                    mutation = { controller.leaveGroup(displayName = confirm.groupName) },
                                    onSuccess = {
                                        onLeft()
                                    },
                                )
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            is DetailsConfirm.LeaveSoleAdmin ->
                // Fallback for the (unexpected) no-transfer-candidate case. The normal sole-admin Leave
                // routes to LeaveSoleAdminTransfer or the picker in leave mode (#1131). With no eligible
                // successor, local abandonment is the way out of this gate (#3310).
                GroupSoleAdminLeaveDialog(
                    groupName = confirm.groupName,
                    isDm = isDm,
                    identity = identity,
                    onAbandon = abandonAction@{
                        if (!claimReview()) return@abandonAction
                        actions.reviewAbandonment()
                    },
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
            is DetailsConfirm.LeaveSoleAdminTransfer ->
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = memberHex != null && currentReview && !mutationsBlocked,
                    model =
                        GroupDetailsConfirmationState.TransferThenLeave(
                            memberName = controller.memberDisplayName(confirm.newAdmin),
                            onConfirm = confirmAction@{
                                if (!claimReview()) return@confirmAction
                                actions.runMutation(
                                    action = GroupMutationAction.Leave,
                                    mutation = {
                                        controller.transferAdmin(confirm.newAdmin) &&
                                            controller.leaveGroup(displayName = confirm.groupName)
                                    },
                                    onSuccess = { onLeft() },
                                )
                            },
                        ),
                    onDismiss = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null },
                )
        }
    }

    abandonment.target?.let { target ->
        GroupAbandonmentReviewDialog(
            targets = listOf(target),
            status =
                when {
                    activeMutation?.action == GroupMutationAction.Reset -> GroupAbandonmentStatus.Running
                    abandonment.attempted && controller.lastMutationError != null -> GroupAbandonmentStatus.Failed
                    else -> GroupAbandonmentStatus.Review
                },
            onConfirm = {
                val actingAccount = abandonmentAccount(controller.boundAccountRef, appState.activeAccountRef)
                if (!abandonment.targets(actingAccount, controller.group.groupIdHex)) {
                    abandonment.dismiss()
                } else if (activeMutation == null && !controller.mutationInFlight) {
                    actions.runMutation(
                        action = GroupMutationAction.Reset,
                        mutation = { controller.forgetGroupLocal() },
                        onAccepted = { abandonment.attempted = true },
                        onSuccess = {
                            abandonment.dismiss()
                            onLeft()
                        },
                    )
                }
            },
            onDismiss = abandonment::dismiss,
            appState = appState,
            // The screen's error banner sits behind this modal, so the failed review carries its Copy action.
            error = controller.lastMutationError.takeIf { abandonment.attempted },
            confirmEnabled = mutationOwnerCurrent,
        )
    }
}

/** Re-read each authority fence when claiming an administration confirmation. */
private fun ConversationController.canClaimAdministrationReview(allowDmDeparture: Boolean = false): Boolean =
    when {
        !isSelfAdmin || (isDm && !allowDmDeparture) -> false
        group.pendingConfirmation || group.disbanding || group.disbanded -> false
        else -> memberAdministrationPresentable(memberRosterState, seededSelfMember)
    }
