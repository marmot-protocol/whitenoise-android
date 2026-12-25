package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R

/** Makes [targetRef] an admin of [item]'s group. */
internal suspend fun WhiteNoiseAppState.promoteProfileInGroup(
    targetRef: String,
    item: ChatListItem,
): TransientNotice? = promoteProfileInGroup(targetRef, item.group.groupIdHex, chatRowTitle(item))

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
    val maySend = { mayStillChangeMembers(account, captured, runtime) }
    val mayStart = { mayStartMemberChange(account, captured, runtime) }
    val title = R.string.toast_couldnt_update_admin
    val reportHidden = {
        val name = groupTitle ?: appContext.getString(R.string.unknown)
        reportHiddenMemberChangeFailure(account, title, listOf(name)) { keepsMemberChange(account, captured, runtime) }
    }
    return runCatchingCancellable {
        // The lock is released only while the user decides, and held again for the acknowledgement and retry.
        val promoted =
            withMemberChangeLock(account, groupId) {
                try {
                    mayStart() && commitProfilePromotion(account, groupId, target, mayStart, maySend)
                } catch (declined: GroupChangeDeclinedException) {
                    // The user's own choice to wait ends it quietly. A question withdrawn as the account left does not.
                    if (!mayAskAboutMemberChange(account)) reportHidden()
                    throw declined
                }
            }
        if (promoted && maySend() && activeAccountRef == account) {
            presentConversationTransient(
                accountRef = account,
                groupIdHex = groupId,
                titleRes = R.string.toast_admin_added,
            )
        } else {
            null
        }
    }.onFailure { error ->
        if (maySend() && mayAskAboutMemberChange(account)) {
            presentFailure(title, "PROFILE_GROUP_ADMIN_UPDATE", error)
        } else {
            reportHidden()
        }
    }.getOrNull()
}

/**
 * Sends one promotion under the group's lock. False when [mayStart] stopped holding before it was sent. The committed
 * roster is shown only while [mayShow] holds and [account] is in view.
 */
private suspend fun WhiteNoiseAppState.commitProfilePromotion(
    account: String,
    groupId: String,
    target: String,
    mayStart: () -> Boolean,
    mayShow: () -> Boolean,
): Boolean =
    runGroupChange(
        account,
        groupId,
        stillWanted = { mayAskAboutMemberChange(account) && mayStart() },
        actionLabel = R.string.make_admin,
        affectedMemberIds = listOf(target),
    ) {
        val admitted = isAdmittedGroupChange()
        val result =
            marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                if (!admitted && !mayStart()) return@marmotIo null
                promoteAdminDetailed(account, groupId, target)
            } ?: return@runGroupChange false
        if (mayShow() && activeAccountRef == account) {
            chatsController?.applyProfileGroupDetails(account, result.details)
        }
        true
    }
