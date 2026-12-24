package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** True while the open profile and Welcome still own the decline that was rendered. */
internal fun ConversationController.ownsRenderedDecline(invitation: InviteAcceptanceGeneration): Boolean =
    ownsRetainedForegroundPresentation &&
        canAcceptRenderedInvite(group, invitation)

/**
 * Declines the current pending Welcome, stepping down first only when [stepDownConsent] names this invitation.
 * MDK can step an admin down atomically. Its explicit legacy refusal requires a separate confirmation.
 *
 * [close] shuts the page once: before MDK is asked when no question can follow, otherwise after MDK accepts.
 */
internal suspend fun ConversationController.declineInviteWithConsent(
    stepDownConsent: InviteAcceptanceGeneration?,
    rendered: InviteAcceptanceGeneration? = null,
    close: () -> Unit = {},
): Boolean =
    withMutationLockResult(false) {
        if (inviteAcceptanceResolutionPending) return@withMutationLockResult false
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val invitation = rendered ?: inviteGeneration(group)
        if (rendered != null && !ownsRenderedDecline(rendered)) return@withMutationLockResult false
        if (requestDeclineConsentIfNeeded(invitation, stepDownConsent)) return@withMutationLockResult false
        whileDeclining(invitation) { decline ->
            val stepDownAgreed = stepDownConsent != null
            // MDK can still ask an admin to step down first, so only that page waits for its answer.
            if (stepDownAgreed || !isSelfAdmin) leaveWhileDeclining(decline, close)
            val stillPending = { canFinishDecline(decline, rendered) }
            runCatching {
                val outcome = declinePendingInvite(account, invitation, stepDownAgreed, stillPending)
                if (outcome == InviteDeclineOutcome.NEEDS_STEP_DOWN_CONSENT) askToStepDown(decline)
                if (outcome == InviteDeclineOutcome.DECLINED) settleDeclinedInvite(account, decline, close)
                outcome == InviteDeclineOutcome.DECLINED
            }.getOrElse { failure ->
                failure.rethrowIfCancellation()
                presentInviteDeclineFailure(failure, invitation)
                false
            }
        } ?: false
    }

/**
 * Raises MDK's step-down question on the invitation. When the page is already closed the question waits there until
 * the invitation is opened again, so the user is told why it came back instead of being answered for.
 */
private fun ConversationController.askToStepDown(decline: PendingInviteDecline) {
    inviteDeclineStepDownRequest = decline.invitation
    if (decline.left) {
        appState.present(R.string.toast_couldnt_decline_invite, R.string.invite_decline_step_down_message)
    }
}

/** Shows an accepted decline on the page and the chat list, whichever of them still exist. */
private suspend fun ConversationController.settleDeclinedInvite(
    account: String,
    decline: PendingInviteDecline,
    close: () -> Unit,
) {
    appState.dismissConversationNotifications(account, decline.invitation.groupIdHex)
    val pageOpen = mutationPresentation.ownsCurrentPresentation()
    if (pageOpen && inviteGeneration(group) == decline.invitation) {
        group = group.copy(pendingConfirmation = false, archived = true)
        appState.attachedChatList.applyLocalGroupUpdate(group, account)
        presentConversationTransient(R.string.toast_invite_declined)
    } else if (controllerCleared && ownsLeftDecline(decline)) {
        val declined = (listedGroup ?: group).copy(pendingConfirmation = false, archived = true)
        appState.attachedChatList.applyLocalGroupUpdate(declined, account)
    }
    if (pageOpen && !decline.left) close()
}

/** Revalidate the Welcome, and the page while the user is still on it, immediately before each native operation. */
private fun ConversationController.canFinishDecline(
    decline: PendingInviteDecline,
    rendered: InviteAcceptanceGeneration?,
): Boolean =
    if (decline.left) {
        ownsLeftDecline(decline)
    } else {
        mutationPresentation.ownsCurrentPresentation() &&
            (rendered == null || ownsRenderedDecline(rendered)) &&
            !inviteAcceptanceResolutionPending &&
            group.pendingConfirmation &&
            inviteGeneration(group) == decline.invitation
    }

/**
 * Checks that any explicit consent still names this Welcome and protects a sole admin. Otherwise MDK decides
 * whether the decline is atomic or requires the user to approve a separate step-down.
 */
private fun ConversationController.requestDeclineConsentIfNeeded(
    invitation: InviteAcceptanceGeneration,
    stepDownConsent: InviteAcceptanceGeneration?,
): Boolean {
    inviteDeclineStepDownRequest = null
    if (stepDownConsent != null) return stepDownConsent != invitation
    val soleAdmin = isSoleAdminInvitee()
    if (soleAdmin) appState.present(R.string.toast_make_another_admin_before_leaving, R.string.toast_group_needs_admin)
    return soleAdmin
}

/**
 * Whether this account is the invitation's only admin, from MDK's admin list, which a pending invitation has
 * before its roster loads.
 */
private fun ConversationController.isSoleAdminInvitee(): Boolean = isSelfAdmin && GroupProjector.uniqueAdminCount(group) <= 1

/** Explains a failed decline, giving a sole admin the same guidance as Leave instead of a generic failure. */
private fun ConversationController.presentInviteDeclineFailure(
    failure: Throwable,
    invitation: InviteAcceptanceGeneration,
) {
    when {
        failure is MarmotKitException.WouldRemoveLastAdmin &&
            failure.groupIdHex.equals(invitation.groupIdHex, ignoreCase = true) ->
            appState.present(R.string.toast_make_another_admin_before_leaving, R.string.toast_group_needs_admin)
        failure is MarmotKitException.GroupCatchingUp ->
            appState.present(R.string.toast_couldnt_decline_invite, R.string.invite_decline_wait_for_sync)
        failure is MarmotKitException.GroupCommitUndelivered ->
            appState.present(R.string.toast_couldnt_decline_invite, R.string.invite_decline_check_delivery)
        else -> appState.presentFailure(R.string.toast_couldnt_decline_invite, "GROUP_INVITE_DECLINE", failure)
    }
}

/**
 * Serializes decline with commits and rechecks the original invitation after a legacy step-down. MDK refusing an
 * admin's decline steps down only when [stepDownAgreed], otherwise the caller asks the user first.
 */
private suspend fun ConversationController.declinePendingInvite(
    account: String,
    invitation: InviteAcceptanceGeneration,
    stepDownAgreed: Boolean,
    stillPending: () -> Boolean,
): InviteDeclineOutcome {
    val groupIdHex = invitation.groupIdHex
    return appState.withGroupCommitLock(account, groupIdHex) {
        if (!stillPending()) return@withGroupCommitLock InviteDeclineOutcome.STALE
        try {
            // MDK accepts only a group ID. A new tap must confirm the current Welcome after an advisory refusal.
            appState.marmotIo { declineGroupInvite(account, groupIdHex) }
            InviteDeclineOutcome.DECLINED
        } catch (refusal: MarmotKitException.AdminCannotSelfRemove) {
            if (!refusal.groupIdHex.equals(groupIdHex, ignoreCase = true)) throw refusal
            if (!stepDownAgreed) return@withGroupCommitLock InviteDeclineOutcome.NEEDS_STEP_DOWN_CONSENT
            if (!stillPending()) return@withGroupCommitLock InviteDeclineOutcome.STALE
            withContext(NonCancellable) {
                val demotion =
                    appState.runGroupChange(account, groupIdHex, askUser = false, actionLabel = R.string.decline) {
                        appState.marmotIo(MarmotTraceSection.SELF_DEMOTE_ADMIN) {
                            selfDemoteAdminDetailed(account, groupIdHex)
                        }
                    }
                // A closed page gets no updates, so MDK's own answer also shows whether a new Welcome took over.
                val current = demotion.details.group
                val replaced = current.pendingConfirmation && inviteGeneration(current) != invitation
                if (replaced || !stillPending()) {
                    refreshReplacedInviteRoster(account, groupIdHex)
                    return@withContext InviteDeclineOutcome.STALE
                }
                applyMutationDetails(account, demotion.details)
                if (stillPending()) {
                    appState.marmotIo { declineGroupInvite(account, groupIdHex) }
                    InviteDeclineOutcome.DECLINED
                } else {
                    InviteDeclineOutcome.STALE
                }
            }
        }
    }
}

/**
 * Declines the rendered Welcome in one native operation. If MDK requires a separate admin step-down,
 * the controller asks for consent before changing roles.
 */
internal suspend fun ConversationController.declineInvite(
    rendered: InviteAcceptanceGeneration,
    close: () -> Unit = {},
) = declineInviteWithConsent(
    stepDownConsent = null,
    rendered = rendered,
    close = close,
)
