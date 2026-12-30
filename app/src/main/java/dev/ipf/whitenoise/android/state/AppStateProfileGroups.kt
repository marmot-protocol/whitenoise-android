package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle

/** Clears transient actions when the native runtime changes. An account change alone keeps confirmed group changes. */
internal fun WhiteNoiseAppState.clearTransientProfileAndRosterActions() {
    profileSave.clear()
    profileGroupInvites.clear()
    groupRosterChanges.clear()
}

internal val WhiteNoiseAppState.profileGroupPickerRevision: Long
    get() = chatsController?.memberSnapshotsRevision ?: 0L

internal val WhiteNoiseAppState.groupPresentationChatsController: ChatsController?
    get() = chatsController

/** The chat list's title for [groupIdHex] while the chat list shows [accountRef], or null when it is not listed. */
internal fun WhiteNoiseAppState.chatTitle(
    accountRef: String,
    groupIdHex: String,
): String? = chatItem(accountRef, groupIdHex)?.let(::chatRowTitle)

/** The title the chat list shows for [item]. */
internal fun WhiteNoiseAppState.chatRowTitle(item: ChatListItem): String {
    val copy = notificationGroupTitleCopy(appContext)
    return chatListItemDisplayTitle(item, this, copy)
}

/** The chat list's row for [groupIdHex] while the chat list shows [accountRef], or null when it is not listed. */
internal fun WhiteNoiseAppState.chatItem(
    accountRef: String,
    groupIdHex: String,
): ChatListItem? =
    chatsController
        ?.takeIf { it.accountRef == accountRef }
        ?.let { it.items + it.archivedItems }
        ?.firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }

/**
 * Lowercase ids of the groups where the active account is still inviting [accountIdHex], from a group's member queue or
 * from the running Add to groups operation.
 */
internal fun WhiteNoiseAppState.groupsInvitingProfile(accountIdHex: String): Set<String> {
    val account = activeAccountRef ?: return emptySet()
    val target = accountIdHex.trim()
    return groupRosterChanges.groupsInviting(account, captureMemberChanges(account), target) +
        profileGroupInvites.groupsInviting(target)
}

/**
 * Add to Groups candidates for [accountIdHex], with chats beyond the window from [accountWide]. A group that is
 * still inviting this person, from its Members page or from Add to groups, is left out until that invite settles.
 */
internal fun WhiteNoiseAppState.profileAddableGroupsState(
    accountIdHex: String,
    accountWide: ProfileAccountWideGroups = ProfileAccountWideGroups(),
): ProfileGroupPickerState {
    val state =
        chatsController?.profileAddableGroupsState(accountIdHex, activeAccount?.accountIdHex, accountWide)
            ?: return ProfileGroupPickerState.empty()
    val inviting = groupsInvitingProfile(accountIdHex)
    if (inviting.isEmpty()) return state
    return state.copy(groups = state.groups.filterNot { it.group.groupIdHex.lowercase() in inviting })
}

/** Promote candidates for [accountIdHex], with chats beyond the window from [accountWide]. */
internal fun WhiteNoiseAppState.profilePromotableGroupsState(
    accountIdHex: String,
    accountWide: ProfileAccountWideGroups = ProfileAccountWideGroups(),
): ProfileGroupPickerState =
    chatsController?.profilePromotableGroupsState(accountIdHex, activeAccount?.accountIdHex, accountWide)
        ?: ProfileGroupPickerState.empty()

/** A non-started administration controller uses the existing authoritative mutation contract.
 * It owns no timeline subscriptions; accepted mutations are retained by launchMutation.
 */
internal suspend fun WhiteNoiseAppState.profileMembershipController(
    account: String,
    item: ChatListItem,
): ConversationController? {
    if (activeAccountRef != account || item.isDm()) return null
    val controller =
        ConversationController(
            appState = this,
            initialGroup = item.group,
            accountRefOverride = account,
        )
    var retained = false
    return try {
        runCatchingCancellable { controller.refreshManagementState() }.getOrThrow()
        controller.takeIf { activeAccountRef == account && it.managementState != null }?.also { retained = true }
    } finally {
        if (!retained) controller.onCleared()
    }
}

/**
 * Accepts an already-reviewed profile and its role choices. The operation keeps the account that confirmed it, so
 * switching accounts only hides it. That account's sign-out or wipe, or a new runtime, ends it.
 */
internal fun WhiteNoiseAppState.startProfileGroupInvites(
    targetRef: String,
    recipientName: String,
    selectedGroups: List<ProfileGroupInviteTarget>,
): Boolean {
    val ref = targetRef.trim()
    val account = activeAccountRef
    val admitted = account != null && mayAskAboutMemberChange(account) && retainedAccountReactivationRef == null
    if (ref.isEmpty() || account == null || !admitted) return false
    val runtime = marmotOrNull() ?: return false
    val captured = captureMemberChanges(account)
    val targets =
        selectedGroups
            .map { it.copy(groupIdHex = it.groupIdHex.trim()) }
            .filter { it.groupIdHex.isNotEmpty() }
            .distinctBy { it.groupIdHex.lowercase() }
    // A sign-out of this account may still fail, so only its completion ends the operation. Waiting destinations hold
    // for it to end before they are sent.
    val stillOwned = { keepsMemberChange(account, captured, runtime) }
    return profileGroupInvites.start(
        account = account,
        recipientIdHex = ref,
        recipientName = recipientName,
        targets = targets,
        stillOwned = stillOwned,
        isShown = { activeAccountRef == account },
        staysInView = { staysInView(account) },
        reportHidden = { notAdded ->
            val titles = notAdded.map { it.title }
            reportHiddenMemberChangeFailure(account, R.string.toast_couldnt_add_members, titles, stillOwned)
        },
        invite = { group, stillWanted ->
            val result =
                inviteProfileToGroup(
                    account = account,
                    groupIdHex = group.groupIdHex,
                    ref = ref,
                    stillWanted = { stillWanted() && mayStartMemberChange(account, captured, runtime) },
                    stillKept = stillOwned,
                    makeAdmin = group.makeAdmin,
                )
            result?.fold(
                onSuccess = { ProfileGroupInviteResult.Accepted(it) },
                onFailure = { error ->
                    if (error is GroupChangeDeclinedException) return@fold ProfileGroupInviteResult.Waited
                    val detail = failureDetail(error, profileGroupInviteFailureDetail(account, error, ref))
                    ProfileGroupInviteResult.Failed(privacySafeErrorPresentation("PROFILE_GROUP_INVITE", error, detail))
                },
            ) ?: ProfileGroupInviteResult.Unanswered
        },
    )
}

/**
 * Invites [ref] to one group of a profile fan-out. Fails with [GroupChangeDeclinedException] when the user chose to
 * wait on that group's change question, and returns null when the change stopped applying before they chose. Either way
 * only that group stays uninvited; cancellation still propagates and stops the fan-out.
 * Waiting for the group's lock can outlast [account]'s sign-in or the runtime, so [stillWanted] is checked under the
 * lock and again before dispatch. Once acknowledged, the retry finishes on the original runtime so the acknowledgement
 * cannot carry over to another change. Nothing is asked, and no result is shown, while another account is in view.
 */
@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.inviteProfileToGroup(
    account: String,
    groupIdHex: String,
    ref: String,
    stillWanted: () -> Boolean,
    stillKept: () -> Boolean,
    makeAdmin: Boolean,
): Result<InviteAcceptance>? =
    try {
        runCatchingCancellable {
            withMemberChangeLock(account, groupIdHex) {
                if (!stillWanted()) return@withMemberChangeLock null
                val members = listOf(ref)
                val admins = members.takeIf { makeAdmin }.orEmpty()
                val mayAsk = memberChangeQuestionCheck(account)
                runGroupChange(
                    account,
                    groupIdHex,
                    invite = true,
                    stillWanted = { mayAsk() && stillWanted() },
                    actionLabel = R.string.group_action_add_members,
                    affectedMemberIds = members,
                    initialAdminIds = admins.toSet(),
                ) {
                    val admitted = isAdmittedGroupChange()
                    val result =
                        marmotIo(MarmotTraceSection.INVITE_MEMBERS) {
                            if (!admitted && !stillWanted()) return@marmotIo null
                            if (makeAdmin) {
                                inviteMembersDetailedWithInitialAdmins(account, groupIdHex, members, admins)
                            } else {
                                inviteMembersDetailed(account, groupIdHex, members)
                            }
                        }?.requireAcceptedInvite() ?: return@runGroupChange null
                    if (activeAccountRef == account && stillKept()) {
                        chatsController?.applyProfileGroupDetails(account, result.details)
                    }
                    result.inviteAcceptance()
                }
            }
        }.fold(
            onSuccess = { acceptance -> acceptance?.let { Result.success(it) } },
            onFailure = { Result.failure<InviteAcceptance>(it) },
        )
    } catch (declined: GroupChangeDeclinedException) {
        if (declined.withdrawn) null else Result.failure(declined)
    }

/** The failure guidance for an invite, naming the recipient [ref] under [account]'s own nicknames when relevant. */
private fun WhiteNoiseAppState.profileGroupInviteFailureDetail(
    account: String,
    error: Throwable,
    ref: String,
): AppText {
    val nameFor: (String) -> String = { displayNameForAccount(account, it) }
    return if (isDuplicateSignatureKeyError(error.readableMessage())) {
        AppText.Resource(R.string.toast_couldnt_add_member_duplicate_detail, listOf(nameFor(ref)))
    } else {
        inviteFailureDetail(
            error,
            nameFor,
            if (error is MarmotKitException.InvalidKeyPackageEvent) nameFor(ref) else null,
        )
    }
}
