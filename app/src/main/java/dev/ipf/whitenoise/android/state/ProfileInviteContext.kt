package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/**
 * The chat a profile was opened from (#6279): its account, its group, and whether the chat withheld its pictures then,
 * as an unanswered invitation or a chat the user left or was removed from. It travels with that presentation like
 * [ProfileGroupContext], so a profile opened from a lookup, a link or a code carries none. [groupIdHex] is null for a
 * list of people, where whatever the user knows the person from decides.
 */
internal data class ProfileInviteContext(
    val accountRef: String?,
    val groupIdHex: String?,
    val withheldAtOpening: Boolean,
)

/** The chat the presented profile was opened from, or null for any other profile. */
internal val WhiteNoiseAppState.pendingProfileInvite: ProfileInviteContext?
    get() = pendingProfileSheet.pendingProfileInvite

/** This conversation as the chat a profile is opened from. */
internal val ConversationController.profileInvite: ProfileInviteContext
    get() = ProfileInviteContext(boundAccountRef, group.groupIdHex, withheldAtOpening = withholdsPictures)

/** Runs [present], so a profile it opens, at once or after a key lookup, belongs to this conversation. */
internal fun ConversationController.openingProfile(present: () -> Unit) {
    appState.pendingProfileSheet.openedFrom(profileInvite, present)
}

/** Opens the person of a chat-list row, as part of the chat [item] shows. */
internal fun WhiteNoiseAppState.openChatRowProfile(
    item: ChatListItem,
    accountRef: String?,
    accountIdHex: String,
    onOpenProfile: (String) -> Unit,
) {
    val withheld = chatListAvatarFetchEligibility(item, accountRef).picturesWithheld
    val invite = ProfileInviteContext(accountRef, item.group.groupIdHex, withheldAtOpening = withheld)
    pendingProfileSheet.openedFrom(invite) { openAccountProfileWith(accountIdHex, onOpenProfile) }
}

/**
 * Whether the people of [invite] show initials now. A departure starts that at once. Once pictures were withheld,
 * only a joined chat ends it, and a group that is not loaded right now keeps what it had when the profile opened.
 * [conversation] is the open page.
 */
internal fun WhiteNoiseAppState.holdsInvitePictures(
    invite: ProfileInviteContext,
    conversation: ConversationController?,
): Boolean {
    val groupIdHex = invite.groupIdHex ?: return invite.withheldAtOpening
    val page = conversation?.takeIf { it.shows(invite) }
    if (page != null) {
        val confirmed = page.inviteConfirmationAuthority.isConfirmed(page.group)
        val joined = page.selfMembership.stays || page.group.isJoined(confirmed)
        return page.withholdsPictures || (invite.withheldAtOpening && !joined)
    }
    val row =
        attachedChatList.forAccount(invite.accountRef)?.currentChatListItemForPreWarm(groupIdHex)
            ?: return invite.withheldAtOpening
    return chatListAvatarFetchEligibility(row, invite.accountRef).picturesWithheld ||
        (invite.withheldAtOpening && !row.group.isJoined())
}

/**
 * Whether the user is in this group. A declined invitation is archived, so an archived group counts only when MDK
 * [confirmed] the Join. An admin whose leave MDK holds back is still in it.
 */
private fun AppGroupRecordFfi.isJoined(confirmed: Boolean = false): Boolean =
    when (selfMembership) {
        SelfMembershipFfi.MEMBER -> confirmed || !archived
        SelfMembershipFfi.LEFT -> leaveBlocked
        else -> false
    }
