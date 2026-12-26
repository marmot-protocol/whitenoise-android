package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle

/** Clears transient actions before either the active account or the native runtime can change. */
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
): String? =
    chatItem(accountRef, groupIdHex)
        ?.let { chatListItemDisplayTitle(it, this, notificationGroupTitleCopy(appContext)) }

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
    val activation = accountSwitchHandoff.captureForAccount(account) ?: return emptySet()
    val target = accountIdHex.trim()
    return groupRosterChanges.groupsInviting(account, runtimeGeneration, activation, target) +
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

/** Makes [targetRef] an admin of [groupIdHex] and returns the notice that says it is done or still being sent. */
suspend fun WhiteNoiseAppState.promoteProfileInGroup(
    targetRef: String,
    groupIdHex: String,
): TransientNotice? {
    val target = targetRef.trim()
    val groupId = groupIdHex.trim()
    val account = activeAccountRef
    if (target.isEmpty() || groupId.isEmpty() || account == null) return null
    val activation = accountSwitchHandoff.captureForAccount(account) ?: return null
    val runtime = runtimeGeneration
    // The account's name alone would also hold after a switch away and back, which starts a new activation.
    val stillCurrent = {
        activeAccountRef == account &&
            runtimeGeneration == runtime &&
            accountSwitchHandoff.isCurrent(activation) &&
            !signOutInProgress &&
            !wipeInProgress
    }
    return runCatchingCancellable {
        // The lock is released only while the user decides, and held again for the acknowledgement and retry.
        val outcome =
            withGroupCommitLock(account, groupId) {
                if (!stillCurrent()) return@withGroupCommitLock null
                runGroupChange(
                    account,
                    groupId,
                    actionLabel = R.string.make_admin,
                    affectedMemberIds = listOf(target),
                ) {
                    val result =
                        marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                            promoteAdminDetailed(account, groupId, target)
                        }
                    if (stillCurrent()) chatsController?.applyProfileGroupDetails(account, result.details)
                    result.adminOutcome()
                }
            }
        when {
            outcome == null || !stillCurrent() -> null
            outcome == GroupAdministrationCommitOutcome.STILL_SENDING ->
                presentGroupChangeStillSending(account, groupId)
            else -> presentConversationTransient(account, groupId, R.string.toast_admin_added)
        }
    }.getOrElse { error ->
        val change = OptimisticGroupRosterMutation.SetAdmin(target, admin = true)
        presentProfileRoleFailure(account, groupId, change, error, stillCurrent)
    }
}

/** Accepts an already-reviewed profile and its role choices under the current account and runtime. */
internal fun WhiteNoiseAppState.startProfileGroupInvites(
    targetRef: String,
    recipientName: String,
    selectedGroups: List<ProfileGroupInviteTarget>,
): Boolean {
    val ref = targetRef.trim()
    val account = activeAccountRef
    val activation = account?.let(accountSwitchHandoff::captureForAccount)
    if (ref.isEmpty() || account == null || activation == null) return false
    val generation = runtimeGeneration
    val runtime = marmotOrNull() ?: return false
    val targets =
        selectedGroups
            .map { it.copy(groupIdHex = it.groupIdHex.trim()) }
            .filter { it.groupIdHex.isNotEmpty() }
            .distinctBy { it.groupIdHex.lowercase() }
    val stillOwned = {
        activeAccountRef == account &&
            runtimeGeneration == generation &&
            marmotOrNull() === runtime &&
            accountSwitchHandoff.isCurrent(activation) &&
            !signOutInProgress &&
            !wipeInProgress &&
            retainedAccountReactivationRef == null
    }
    return profileGroupInvites.start(
        account = account,
        recipientIdHex = ref,
        recipientName = recipientName,
        targets = targets,
        stillOwned = stillOwned,
        invite = { group, stillWanted ->
            val result =
                inviteProfileToGroup(
                    account = account,
                    groupIdHex = group.groupIdHex,
                    ref = ref,
                    stillWanted = stillWanted,
                    stillOwned = stillOwned,
                    makeAdmin = group.makeAdmin,
                )
            result?.fold(
                onSuccess = { ProfileGroupInviteResult.Accepted(it) },
                onFailure = { error ->
                    val detail = failureDetail(error, profileGroupInviteFailureDetail(error, ref))
                    ProfileGroupInviteResult.Failed(privacySafeErrorPresentation("PROFILE_GROUP_INVITE", error, detail))
                },
            ) ?: ProfileGroupInviteResult.Waited
        },
    )
}

/**
 * Invites [ref] to one group of a profile fan-out. Returns null when the user chose to wait on that group's
 * change question, so only that group stays uninvited; cancellation still propagates and stops the fan-out.
 * Waiting for the group's lock can outlast [account] or the runtime, so [stillWanted] is checked under the lock
 * and again before dispatch. Once acknowledged, the retry finishes on the original runtime so the acknowledgement
 * cannot carry over to another change. [stillOwned] keeps an earlier account's result out of the current UI.
 */
@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.inviteProfileToGroup(
    account: String,
    groupIdHex: String,
    ref: String,
    stillWanted: () -> Boolean,
    stillOwned: () -> Boolean,
    makeAdmin: Boolean,
): Result<InviteAcceptance>? =
    try {
        runCatchingCancellable {
            withGroupCommitLock(account, groupIdHex) {
                if (!stillWanted()) return@withGroupCommitLock null
                val members = listOf(ref)
                val admins = members.takeIf { makeAdmin }.orEmpty()
                runGroupChange(
                    account,
                    groupIdHex,
                    invite = true,
                    stillWanted = stillWanted,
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
                    if (stillOwned()) {
                        chatsController?.applyProfileGroupDetails(account, result.details)
                    }
                    result.inviteAcceptance()
                }
            }
        }.fold(
            onSuccess = { acceptance -> acceptance?.let { Result.success(it) } },
            onFailure = { Result.failure<InviteAcceptance>(it) },
        )
    } catch (_: GroupChangeDeclinedException) {
        null
    }

/** The failure guidance for an invite, naming the recipient [ref] when relevant. */
private fun WhiteNoiseAppState.profileGroupInviteFailureDetail(
    error: Throwable,
    ref: String,
): AppText =
    if (isDuplicateSignatureKeyError(error.readableMessage())) {
        AppText.Resource(R.string.toast_couldnt_add_member_duplicate_detail, listOf(displayName(ref)))
    } else {
        inviteFailureDetail(
            error,
            ::displayName,
            if (error is MarmotKitException.InvalidKeyPackageEvent) displayName(ref) else null,
        )
    }
