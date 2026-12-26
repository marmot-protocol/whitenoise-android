package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.withholdsPictures

/**
 * Whether the pictures of one chat may be requested right now (#6279). Every download of such a picture can wait
 * behind others, so it asks here when its turn comes. The answer is the chat's own rule over MDK's records, the one the
 * chat list holds and the one of the open [page], and it is no while the user is leaving the chat. The user's own
 * pictures never wait. Whether someone is blocked is decided by the place that shows them.
 */
internal data class ChatPictures(
    val appState: WhiteNoiseAppState,
    val accountRef: String?,
    val groupIdHex: String,
    val page: ConversationController? = null,
) : PicturePermission {
    /** Whether this is the permission for [group] of [account]. */
    fun isFor(
        account: String?,
        group: String,
    ): Boolean = accountRef == account && groupIdHex.equals(group, ignoreCase = true)

    /** The user's own picture always, and everything else while no record of this chat withholds it. */
    override fun allows(owner: String?): Boolean = ownsProfile(owner) || !withheld()

    /** Whether [owner] is one of the accounts on this device. */
    private fun ownsProfile(owner: String?): Boolean =
        appState.accounts.any { account ->
            account.accountIdHex.equals(owner, ignoreCase = true)
        }

    /**
     * The rule over every record of this chat, because MDK reports a leave to each of them on its own. A join that
     * MDK has not confirmed is the [page]'s to judge while it is open, and the chat list's otherwise.
     */
    private fun withheld(): Boolean {
        val list = appState.attachedChatList
        val withheldHere = page?.withholdsPictures ?: list.unconfirmedInviteJoins.isUnconfirmed(accountRef, groupIdHex)
        return withheldHere ||
            list.leavingChats.contains(accountRef, groupIdHex) ||
            list
                .forAccount(accountRef)
                ?.groupRecordsById
                ?.get(groupIdHex)
                ?.withholdsPictures == true
    }
}

/**
 * The permission for a profile opened from [chat]. [personHex]'s pictures belong to that chat, and so do everyone's
 * while that person's key is still being read. Other people on the profile are not part of it.
 */
internal data class ProfilePictures(
    val chat: ChatPictures,
    val personHex: String?,
) : PicturePermission {
    /** Another person's picture at once, and [personHex]'s while [chat] allows it. */
    override fun allows(owner: String?): Boolean {
        val someoneElse = personHex != null && !personHex.equals(owner, ignoreCase = true)
        return someoneElse || chat.allows(owner)
    }
}

/** The pictures of the chat a profile was opened from. [conversation] is the open page, if it shows that chat. */
internal fun WhiteNoiseAppState.chatPictures(
    invite: ProfileInviteContext,
    conversation: ConversationController?,
): ChatPictures = ChatPictures(this, invite.accountRef, invite.groupIdHex, conversation?.takeIf { it.shows(invite) })

/** Whether this page shows the chat [invite] names. */
internal fun ConversationController.shows(invite: ProfileInviteContext): Boolean =
    boundAccountRef == invite.accountRef && group.groupIdHex.equals(invite.groupIdHex, ignoreCase = true)
