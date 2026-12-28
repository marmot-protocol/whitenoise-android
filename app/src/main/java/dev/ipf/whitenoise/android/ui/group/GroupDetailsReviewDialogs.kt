package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.forgetGroupLocal
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.isRosterTargetBusy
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
        fun currentRoster(): Pair<Set<String>, Set<String>> =
            controller.members.map { it.memberIdHex.lowercase(Locale.ROOT) }.toSet() to
                controller.group.admins
                    .map { it.lowercase(Locale.ROOT) }
                    .toSet()

        val roster = currentRoster()
        val reviewTicket = pendingReview.ticket
        val reviewedRoster = remember(reviewTicket) { roster }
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
                reviewedRoster == roster &&
                controller.isSelfMember &&
                (!administration || controller.canClaimAdministrationReview(allowDmDeparture = departureHandover))
        LaunchedEffect(currentReview, reviewTicket) {
            if (!currentReview && pendingReview.ticket === reviewTicket) pendingConfirm = null
        }

        /** Claims the pending review only while its ticket, account, runtime and roster still match. */
        fun claimReview(): Boolean {
            val claimed =
                when {
                    pendingReview.ticket !== reviewTicket || pendingConfirm == null -> false
                    controller.boundAccountRef != appState.activeAccountRef -> false
                    reviewRuntime != appState.runtimeGeneration -> false
                    reviewedRoster != currentRoster() || !controller.isSelfMember -> false
                    administration &&
                        !controller.canClaimAdministrationReview(allowDmDeparture = departureHandover) -> false
                    controller.blocksGroupReview(confirm, activeMutation) -> false
                    appState.signOutInProgress || appState.wipeInProgress -> false
                    else -> {
                        pendingConfirm = null
                        true
                    }
                }
            if (!claimed && pendingReview.ticket === reviewTicket) pendingConfirm = null
            return claimed
        }

        val dismissReview: () -> Unit = { if (pendingReview.ticket === reviewTicket) pendingConfirm = null }

        fun confirmMutation(
            action: GroupMutationAction,
            mutation: suspend () -> Boolean,
            target: String? = null,
            onSuccess: () -> Unit = {},
        ): () -> Unit =
            {
                if (claimReview()) {
                    actions.runMutation(
                        action = action,
                        mutation = mutation,
                        target = target,
                        onSuccess = onSuccess,
                    )
                }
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
        val model: GroupDetailsConfirmationState? =
            when (confirm) {
                is DetailsConfirm.RemoveMember ->
                    GroupDetailsConfirmationState.RemoveMember(
                        memberName = controller.memberDisplayName(confirm.member),
                        onConfirm =
                            confirmMutation(
                                action = GroupMutationAction.RemoveMember,
                                mutation = { controller.removeMember(confirm.member) },
                                target = confirm.member.memberIdHex,
                            ),
                    )
                is DetailsConfirm.TransferAdmin ->
                    GroupDetailsConfirmationState.TransferAdmin(
                        memberName = controller.memberDisplayName(confirm.member),
                        onConfirm =
                            confirmMutation(
                                action = GroupMutationAction.TransferAdmin,
                                mutation = { controller.transferAdmin(confirm.member) },
                                target = confirm.member.memberIdHex,
                            ),
                    )
                is DetailsConfirm.StepDownAdmin ->
                    GroupDetailsConfirmationState.StepDown(
                        onConfirm =
                            confirmMutation(
                                action = GroupMutationAction.SelfDemoteAdmin,
                                mutation = { controller.stepDownAsAdmin() },
                                target = confirm.member.memberIdHex,
                            ),
                    )
                DetailsConfirm.StepDownSoleAdmin ->
                    GroupDetailsConfirmationState.StepDownSoleAdmin(
                        onConfirm = { if (claimReview()) showTransferAdmin = true },
                    )
                is DetailsConfirm.Leave ->
                    // Process-lifetime scope so a swipe-dismiss mid-leave doesn't
                    // kill the toast/refresh; onDismiss + onLeft are safe Compose
                    // state writes from Main.immediate.
                    GroupDetailsConfirmationState.Leave(
                        groupName = confirm.groupName,
                        onConfirm =
                            confirmMutation(
                                action = GroupMutationAction.Leave,
                                mutation = { controller.leaveGroup(displayName = confirm.groupName) },
                                onSuccess = onLeft,
                            ),
                    )
                // A sole member dissolves the group instead of choosing an impossible successor.
                is DetailsConfirm.LeaveSoleMember ->
                    GroupDetailsConfirmationState.LeaveSoleMember(
                        groupName = confirm.groupName,
                        onConfirm =
                            confirmMutation(
                                action = GroupMutationAction.Leave,
                                mutation = { controller.leaveGroup(displayName = confirm.groupName) },
                                onSuccess = onLeft,
                            ),
                    )
                is DetailsConfirm.LeaveSoleAdminTransfer ->
                    GroupDetailsConfirmationState.TransferThenLeave(
                        memberName = controller.memberDisplayName(confirm.newAdmin),
                        onConfirm =
                            confirmMutation(
                                action = GroupMutationAction.Leave,
                                mutation = {
                                    controller.transferAdmin(confirm.newAdmin) &&
                                        controller.leaveGroup(displayName = confirm.groupName)
                                },
                                onSuccess = onLeft,
                            ),
                    )
                is DetailsConfirm.LeaveSoleAdmin -> null
            }
        if (confirm is DetailsConfirm.LeaveSoleAdmin) {
            // Fallback for the (unexpected) no-transfer-candidate case. The normal sole-admin Leave
            // routes to LeaveSoleAdminTransfer or the picker in leave mode (#1131). With no eligible
            // successor, local abandonment is the way out of this gate (#3310).
            GroupSoleAdminLeaveDialog(
                groupName = confirm.groupName,
                isDm = isDm,
                identity = identity,
                onAbandon = { if (claimReview()) actions.reviewAbandonment() },
                onDismiss = dismissReview,
            )
        } else if (model != null) {
            key(confirm::class) {
                val validConfirmation = memberHex != null && currentReview && mutationOwnerCurrent
                GroupDetailsConfirmation(
                    ownerKey = reviewTicket,
                    identity = identity,
                    confirmEnabled = validConfirmation && !controller.blocksGroupReview(confirm, activeMutation),
                    model = model,
                    onDismiss = dismissReview,
                )
            }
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

/** A removal waits only on its own target, while other reviews keep the general group mutation gate. */
private fun ConversationController.blocksGroupReview(
    confirm: DetailsConfirm,
    activeMutation: ActiveGroupMutation?,
): Boolean =
    activeMutation != null ||
        when (confirm) {
            is DetailsConfirm.RemoveMember -> isRosterTargetBusy(confirm.member.memberIdHex)
            else -> mutationInFlight
        }

/** Re-read each authority fence when claiming an administration confirmation. */
private fun ConversationController.canClaimAdministrationReview(allowDmDeparture: Boolean = false): Boolean =
    when {
        !isSelfAdmin || (isDm && !allowDmDeparture) -> false
        group.pendingConfirmation || group.disbanding || group.isRetired -> false
        else -> memberAdministrationPresentable(memberRosterState, seededSelfMember)
    }
