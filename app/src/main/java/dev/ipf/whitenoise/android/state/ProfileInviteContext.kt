package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/**
 * The unanswered invitation a profile was opened from (#6279): the account that received it and its group. It travels
 * with that presentation like [ProfileGroupContext], so a profile opened from anywhere else carries none.
 */
internal data class ProfileInviteContext(
    val accountRef: String?,
    val groupIdHex: String,
)

/** The invitation the presented profile was opened from, or null for any other profile. */
internal val WhiteNoiseAppState.pendingProfileInvite: ProfileInviteContext?
    get() = pendingProfileSheet.pendingProfileInvite

/** This conversation as the invitation a profile is opened from, or null once the user has joined it. */
internal val ConversationController.profileInvite: ProfileInviteContext?
    get() = ProfileInviteContext(boundAccountRef, group.groupIdHex).takeIf { automaticMediaBlockedByPendingInvite }

/** Runs [present], so a profile it opens, at once or after a key lookup, belongs to this conversation's invitation. */
internal fun ConversationController.openingProfile(present: () -> Unit) {
    appState.pendingProfileSheet.openedFrom(profileInvite, present)
}

/** Opens the person of a chat-list row, as part of the invitation while [item] is an unanswered one. */
internal fun WhiteNoiseAppState.openChatRowProfile(
    item: ChatListItem,
    accountRef: String?,
    accountIdHex: String,
    onOpenProfile: (String) -> Unit,
) {
    val invite =
        ProfileInviteContext(accountRef, item.group.groupIdHex)
            .takeIf { chatListAvatarFetchEligibility(item, accountRef).pendingInvite }
    pendingProfileSheet.openedFrom(invite) { openAccountProfileWith(accountIdHex, onOpenProfile) }
}

/**
 * Whether the people of [invite] still show initials. Only a joined chat ends that: a declined invitation is no longer
 * pending either, and a group that is not loaded right now may still be unanswered. [conversation] is the open page.
 */
internal fun WhiteNoiseAppState.holdsInvitePictures(
    invite: ProfileInviteContext,
    conversation: ConversationController?,
): Boolean {
    val page =
        conversation?.takeIf {
            it.boundAccountRef == invite.accountRef && it.group.groupIdHex.equals(invite.groupIdHex, ignoreCase = true)
        }
    if (page != null) {
        val confirmed = page.inviteConfirmationAuthority.isConfirmed(page.group)
        return page.automaticMediaBlockedByPendingInvite || !page.group.isJoined(confirmed)
    }
    val row = attachedChatList.forAccount(invite.accountRef)?.currentChatListItemForPreWarm(invite.groupIdHex)
    return row == null || chatListAvatarFetchEligibility(row, invite.accountRef).pendingInvite || !row.group.isJoined()
}

/**
 * Whether the user is in this group. A decline archives the group before MDK reports that the user left, so an
 * archived group counts only when MDK [confirmed] the Join.
 */
private fun AppGroupRecordFfi.isJoined(confirmed: Boolean = false): Boolean =
    when (selfMembership) {
        SelfMembershipFfi.MEMBER -> confirmed || !archived
        else -> false
    }
