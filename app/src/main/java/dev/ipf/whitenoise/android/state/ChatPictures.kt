package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.withholdsPictures

/**
 * Whether the pictures of one chat may be requested right now (#6279). Every download of such a picture can wait
 * behind others, so it asks here when its turn comes. The answer is the chat's own rule over MDK's records, which are
 * the row and the group record in the chat list and the record of the open [page]. It is no while the user is leaving
 * the chat, and for a chat that none of them knows, because it was deleted or its membership is still being read. The
 * user's own pictures never wait. Whether someone is blocked is decided by the place that shows them.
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

    /** The user's own picture always, and everything else while the user is known to be in this chat. */
    override fun allows(owner: String?): Boolean {
        if (appState.ownsProfile(owner)) return true
        return !isWithheld() && (openPage != null || listed == false)
    }

    /**
     * Whether any record of this chat withholds its pictures, because MDK reports a departure to each of them on its
     * own. A [page] that has closed keeps its last no: it can have heard of a departure before the chat list, and only
     * the downloads it left behind still ask here, because whatever is drawn later has a permission of its own. A join
     * that MDK has not confirmed is the [page]'s to judge while it is open, and the chat list's otherwise.
     */
    fun isWithheld(): Boolean {
        val lists = appState.attachedChatList
        val unconfirmed = openPage == null && lists.unconfirmedInviteJoins.isUnconfirmed(accountRef, groupIdHex)
        return unconfirmed ||
            page?.withholdsPictures == true ||
            lists.leavingChats.contains(accountRef, groupIdHex) ||
            listed == true
    }

    /** The [page] while it is open. A closed page hears of no change any more, so only the chat list can say yes. */
    private val openPage: ConversationController?
        get() = page?.takeUnless { it.controllerCleared }

    /** What the chat list says, or null when it does not know this chat. */
    private val listed: Boolean?
        get() {
            val list = appState.attachedChatList.answering.forAccount(accountRef)
            return list?.withholdsPicturesOf(groupIdHex)
        }
}

/** Whether [groupIdHex] withholds its pictures by its row or its group record, or null when neither knows it. */
private fun ChatsController.withholdsPicturesOf(groupIdHex: String): Boolean? {
    val row = chatRowsByGroup.withholdsPictures(chatRowKey(groupIdHex))
    val record = groupRecordsById[groupIdHex]?.withholdsPictures
    return if (row == true || record == true) true else row ?: record
}

/** Whether [owner] is one of the accounts on this device. */
internal fun WhiteNoiseAppState.ownsProfile(owner: String?): Boolean =
    accounts.any { account ->
        account.accountIdHex.equals(owner, ignoreCase = true)
    }

/**
 * The permission for a profile. [personHex]'s pictures follow [person], and so do everyone's while that person's key is
 * still being read. Other people on the profile follow [others].
 */
internal data class ProfilePictures(
    val person: PicturePermission,
    val personHex: String?,
    val others: PicturePermission,
) : PicturePermission {
    /** Whether [person] lets [owner]'s picture load, or [others] for anyone but the person of this profile. */
    override fun allows(owner: String?): Boolean {
        val someoneElse = personHex != null && !personHex.equals(owner, ignoreCase = true)
        return if (someoneElse) others.allows(owner) else person.allows(owner)
    }
}

/**
 * The permission for the person of a profile that was opened from [origin]: the chat it names, or [people] for a list.
 * Without an origin the user looked the person up. [conversation] is the open page, if it shows that chat.
 */
internal fun WhiteNoiseAppState.picturesFrom(
    origin: ProfileInviteContext?,
    conversation: ConversationController?,
    people: PicturePermission,
): PicturePermission =
    when {
        origin == null -> LookedUpPictures
        origin.groupIdHex == null -> people
        else -> ChatPictures(this, origin.accountRef, origin.groupIdHex, conversation?.takeIf { it.shows(origin) })
    }

/** Whether this page shows the chat [invite] names. */
internal fun ConversationController.shows(invite: ProfileInviteContext): Boolean =
    boundAccountRef == invite.accountRef && group.groupIdHex.equals(invite.groupIdHex, ignoreCase = true)
