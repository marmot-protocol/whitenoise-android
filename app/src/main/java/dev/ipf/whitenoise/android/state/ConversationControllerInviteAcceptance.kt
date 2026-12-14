package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.launch

/**
 * Resolves the native Join call while every retry remains fenced to the
 * same rendered Welcome and controller owner.
 */
private suspend fun ConversationController.resolveInviteAttempt(attempt: InviteAcceptanceAttempt): AppGroupRecordFfi? {
    var hasResult = false
    val result =
        try {
            runCatchingCancellable {
                retryIdempotentRuntimeMutation(
                    onTransientFailure = { attemptNumber ->
                        Log.w(
                            "DMConversation",
                            "invite acceptance temporarily unavailable; retrying " +
                                "failedAttempt=$attemptNumber",
                        )
                    },
                ) {
                    if (ownsInviteAttempt(attempt)) {
                        inviteAcceptor(attempt.account, attempt.generation.groupIdHex)
                    } else {
                        null
                    }
                }
            }.also { hasResult = true }
        } finally {
            // Cancellation escapes the result helper, but the optimistic projection still needs to settle.
            if (!hasResult) rollbackInviteAttempt(attempt)
        }
    return result.getOrElse { failure ->
        if (failure is MarmotKitException.GroupInviteNotPending) {
            if (ownsInviteAttempt(attempt)) {
                inviteConfirmationAuthority.finish()
                group = group.copy(pendingConfirmation = false)
                inviteAcceptanceAwaitingAuthority = attempt.generation
                appState.attachedChatList.applyLocalGroupUpdate(
                    group,
                    attempt.account,
                    unconfirmedInviteJoin = true,
                )
                refreshMembers()
            }
            return@getOrElse null
        }
        if (rollbackInviteAttempt(attempt)) {
            val blocked = failure is MarmotKitException.PeerPqKeyUnconfirmed
            if (blocked) appState.peerKeyChanges.invalidate()
            val message = if (blocked) R.string.peer_key_invite_blocked else R.string.toast_couldnt_accept_invite
            appState.presentFailure(message, "GROUP_INVITE_ACCEPT", failure)
        }
        null
    }
}

/** Restores the optimistic confirmation and returns whether this attempt can still present its failure. */
private fun ConversationController.rollbackInviteAttempt(attempt: InviteAcceptanceAttempt): Boolean {
    val currentGroup = group
    group = inviteConfirmationAuthority.rollback(currentGroup)
    val ownsPresentation = ownsInviteAcceptanceResult
    if (ownsPresentation && group != currentGroup) {
        appState.attachedChatList.applyLocalGroupUpdate(group, attempt.account, unconfirmedInviteJoin = false)
    }
    return ownsPresentation
}

/** Keeps metadata refreshed during Join while committing confirmation for its current Welcome. */
internal fun ConversationController.applyAcceptedInviteGroup(
    acceptedGroup: AppGroupRecordFfi,
    authorityEpochBefore: Long,
) {
    val confirmed =
        if (mutationPresentation.groupAuthorityEpoch == authorityEpochBefore) {
            acceptedGroup
        } else {
            group.copy(pendingConfirmation = false)
        }
    group = inviteConfirmationAuthority.reconcile(confirmed)
    inviteConfirmationAuthority.finish()
}

/**
 * Dispatches Join only while the rendered invitation remains current to
 * this controller, retaining optimistic state across safe bounded retries.
 */
@Suppress("ComplexCondition", "ReturnCount") // Explicit fences keep stale outcomes side-effect free.
suspend fun ConversationController.acceptInvite(
    notify: Boolean = true,
    renderedGroupIdHex: String = group.groupIdHex,
    renderedWelcomeMessageIdHex: String? = group.viaWelcomeMessageIdHex,
): Boolean =
    withMutationLockResult(false) {
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val invitePeerAccount = inviteAccount
        val previousGroup = group
        val generation = InviteAcceptanceGeneration(renderedGroupIdHex, renderedWelcomeMessageIdHex)
        if (
            !ownsInviteAcceptanceResult ||
            inviteAcceptanceResolutionPending ||
            !canAcceptRenderedInvite(previousGroup, generation)
        ) {
            return@withMutationLockResult false
        }
        val authorityEpochBefore = mutationPresentation.groupAuthorityEpoch
        inviteConfirmationAuthority.begin(previousGroup)
        val optimisticGroup = optimisticAcceptedInvite(previousGroup)
        group = optimisticGroup
        appState.attachedChatList.applyLocalGroupUpdate(optimisticGroup, account, unconfirmedInviteJoin = true)
        val attempt =
            InviteAcceptanceAttempt(account, generation, inviteConfirmationAuthority.revision)
        val acceptedGroup = resolveInviteAttempt(attempt)
        if (acceptedGroup == null) return@withMutationLockResult false
        if (
            !ownsInviteAttempt(attempt) ||
            !acceptedInviteMatchesGeneration(acceptedGroup, generation)
        ) {
            if (ownsInviteAttempt(attempt)) {
                inviteConfirmationAuthority.finish()
                group = group.copy(pendingConfirmation = false)
                inviteAcceptanceAwaitingAuthority = generation
                appState.attachedChatList.applyLocalGroupUpdate(group, account, unconfirmedInviteJoin = true)
                refreshMembers()
            }
            return@withMutationLockResult false
        }
        acceptedInvitePeerAccount = invitePeerAccount
        applyAcceptedInviteGroup(acceptedGroup, authorityEpochBefore)
        appState.attachedChatList.applyLocalGroupUpdate(group, account, unconfirmedInviteJoin = false)
        appState.dismissConversationNotifications(account, generation.groupIdHex)
        // Accepting an invite (re-)joins the group, so clear any stale
        // local self-left latch before refreshMembers() so roster application
        // is allowed to add self back to the roster (issue #787).
        selfMembership.clearSelfLeft()
        if (notify) presentConversationTransient(R.string.toast_invite_accepted)
        inviteStreamScope.launch {
            runBestEffortPostCommitSteps(
                steps =
                    listOf(
                        "members" to { refreshMembers() },
                        "timeline" to { refreshCurrentTimeline(account) },
                        "read-state" to { initializeReadState(account) },
                    ),
                onFailure = { step, throwable ->
                    if (BuildConfig.DEBUG) Log.w("DMConversation", "post-accept $step refresh failed", throwable)
                },
            )
        }
        true
    }
