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
    val title = R.string.toast_couldnt_update_admin
    val reportHidden = {
        val name = groupTitle ?: appContext.getString(R.string.unknown)
        presentHiddenMemberChangeFailure(account, title, listOf(name))
    }
    return runCatchingCancellable {
        // The lock is released only while the user decides, and held again for the acknowledgement and retry.
        val promoted =
            withMemberChangeLock(account, groupId) {
                maySend() && commitProfilePromotion(account, groupId, target, maySend, reportHidden)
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
        when {
            !maySend() -> Unit
            activeAccountRef == account -> presentFailure(title, "PROFILE_GROUP_ADMIN_UPDATE", error)
            else -> reportHidden()
        }
    }.getOrNull()
}

/**
 * Sends one promotion under the group's lock. False when [maySend] stopped holding before it was sent. Choosing to wait
 * at MDK's question ends it quietly; a question withdrawn because [account] was leaving view calls [reportWithdrawn].
 */
private suspend fun WhiteNoiseAppState.commitProfilePromotion(
    account: String,
    groupId: String,
    target: String,
    maySend: () -> Boolean,
    reportWithdrawn: () -> Unit,
): Boolean =
    try {
        runGroupChange(
            account,
            groupId,
            stillWanted = { maySend() && mayAskAboutMemberChange(account) },
            actionLabel = R.string.make_admin,
            affectedMemberIds = listOf(target),
        ) {
            val admitted = isAdmittedGroupChange()
            val result =
                marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                    if (!admitted && !maySend()) return@marmotIo null
                    promoteAdminDetailed(account, groupId, target)
                } ?: return@runGroupChange false
            if (maySend() && activeAccountRef == account) {
                chatsController?.applyProfileGroupDetails(account, result.details)
            }
            true
        }
    } catch (declined: GroupChangeDeclinedException) {
        if (maySend() && !mayAskAboutMemberChange(account)) reportWithdrawn()
        throw declined
    }
