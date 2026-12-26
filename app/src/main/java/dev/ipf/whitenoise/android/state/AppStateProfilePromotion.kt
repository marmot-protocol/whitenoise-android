package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R

/** Makes [targetRef] an admin of [item]'s group. */
internal suspend fun WhiteNoiseAppState.promoteProfileInGroup(
    targetRef: String,
    item: ChatListItem,
): TransientNotice? = promoteProfileInGroup(targetRef, item.group.groupIdHex, chatRowTitle(item))

/** Resolves a member title using this conversation's own account nicknames rather than the active account's. */
internal fun ConversationController.conversationMemberTitle(id: String): String =
    appState.chatMemberTitleForAccount(
        conversationAccountRef,
        id,
    )

/** Resolves a member title using [accountRef]'s own private contact nicknames rather than the active account's. */
internal fun WhiteNoiseAppState.chatMemberTitleForAccount(
    accountRef: String?,
    accountIdHex: String,
): String =
    contactNicknameFor(accountRef, accountIdHex)
        ?: profiles.profileDisplayName(accountIdHex)
        ?: run {
            requestProfile(accountIdHex)
            profiles.cachedUnnamedTitle(accountIdHex)
        }

/**
 * Makes [targetRef] an admin of [groupIdHex] and returns the confirmation for the committed change. Switching accounts
 * while this waits for the group leaves the change to be sent for the account that confirmed it. A failure then names
 * [groupTitle], since that account's groups are out of view.
 */
suspend fun WhiteNoiseAppState.promoteProfileInGroup(
    targetRef: String,
    groupIdHex: String,
    groupTitle: String? = null,
): TransientNotice? {
    val target = targetRef.trim()
    val groupId = groupIdHex.trim()
    val account = activeAccountRef
    if (target.isEmpty() || groupId.isEmpty() || account == null) return null
    val runtime = marmotOrNull()
    val captured = captureMemberChanges(account)
    val owner = GroupRosterQueueOwner(account, groupId, captured)
    val title = R.string.toast_couldnt_update_admin
    if (isProfilePromotionBlockedByQueue(owner, target) || !groupRosterChanges.canAdmit(owner)) {
        present(title, R.string.toast_group_member_changes_busy)
        return null
    }
    val maySend = { mayStillChangeMembers(account, captured, runtime) }
    val mayStart = { mayStartMemberChange(account, captured, runtime) }
    val reportHidden = {
        val name = groupTitle ?: appContext.getString(R.string.unknown)
        reportHiddenMemberChangeFailure(account, title, listOf(name)) { keepsMemberChange(account, captured, runtime) }
    }
    var notice: TransientNotice? = null
    groupRosterChanges.submit(owner, OptimisticGroupRosterMutation.SetAdmin(target, admin = true)) { _, _ ->
        val promoted =
            runCatchingCancellable {
                val reply = runLockedProfilePromotion(account, groupId, target, mayStart, maySend, reportHidden)
                isPromotionConfirmed(account, reply, maySend, reportHidden).also { confirmed ->
                    if (confirmed && maySend() && activeAccountRef == account) {
                        notice =
                            presentConversationTransient(
                                accountRef = account,
                                groupIdHex = groupId,
                                titleRes = R.string.toast_admin_added,
                            )
                    }
                }
            }.onFailure { error ->
                if (error !is GroupChangeDeclinedException) {
                    if (maySend() && mayAskAboutMemberChange(account)) {
                        presentFailure(title, "PROFILE_GROUP_ADMIN_UPDATE", error)
                    } else {
                        reportHidden()
                    }
                }
            }.getOrDefault(false)
        GroupRosterChangeResult(listOf(promoted), authorityUncertain = !promoted)
    }
    return notice
}

/** Runs the promotion under the group lock, keeping already-admin confirmations and withdrawn-question notices. */
@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.runLockedProfilePromotion(
    account: String,
    groupId: String,
    target: String,
    mayStart: () -> Boolean,
    maySend: () -> Boolean,
    reportHidden: () -> Unit,
): SendAcceptDispositionFfi? =
    withMemberChangeLock(account, groupId) {
        try {
            if (mayStart()) commitProfilePromotion(account, groupId, target, mayStart, maySend) else null
        } catch (declined: GroupChangeDeclinedException) {
            // The user's own choice to wait ends it quietly. A question withdrawn before that does not.
            if (declined.withdrawn) reportHidden()
            throw declined
        } catch (_: MarmotKitException.AlreadyAdmin) {
            // A change confirmed on the Members page can wait for the same lock and make them an admin first.
            SendAcceptDispositionFfi.PUBLISHED
        }
    }

/** Whether the Members queue already holds a removal or role change for [target] in [owner]'s group. */
private fun WhiteNoiseAppState.isProfilePromotionBlockedByQueue(
    owner: GroupRosterQueueOwner,
    target: String,
): Boolean = groupRosterChanges.pending(owner).any { it.ownsMember(target) }

/**
 * Whether [reply] confirms the promotion; null means that it was not sent. An unknown completion is not a confirmation:
 * it says so in view, and goes to [reportHidden] when [account] is out of view or a teardown of it has ended [maySend].
 */
private fun WhiteNoiseAppState.isPromotionConfirmed(
    account: String,
    reply: SendAcceptDispositionFfi?,
    maySend: () -> Boolean,
    reportHidden: () -> Unit,
): Boolean {
    val unknown = reply == SendAcceptDispositionFfi.COMPLETION_UNKNOWN
    when {
        !unknown -> Unit
        maySend() && mayAskAboutMemberChange(account) ->
            present(R.string.toast_couldnt_update_admin, R.string.toast_group_member_change_unconfirmed)
        else -> reportHidden()
    }
    return reply != null && !unknown
}

/**
 * Sends one promotion under the group's lock. Null when [mayStart] stopped holding before it was sent. The committed
 * roster is shown only while [mayShow] holds and [account] is in view.
 */
private suspend fun WhiteNoiseAppState.commitProfilePromotion(
    account: String,
    groupId: String,
    target: String,
    mayStart: () -> Boolean,
    mayShow: () -> Boolean,
): SendAcceptDispositionFfi? {
    val mayAsk = memberChangeQuestionCheck(account)
    return runGroupChange(
        account,
        groupId,
        stillWanted = { mayAsk() && mayStart() },
        actionLabel = R.string.make_admin,
        affectedMemberIds = listOf(target),
    ) {
        val admitted = isAdmittedGroupChange()
        val result =
            marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                if (!admitted && !mayStart()) return@marmotIo null
                promoteAdminDetailed(account, groupId, target)
            } ?: return@runGroupChange null
        if (mayShow() && activeAccountRef == account) {
            chatsController?.applyProfileGroupDetails(account, result.details)
        }
        result.summary.acceptDisposition
    }
}
