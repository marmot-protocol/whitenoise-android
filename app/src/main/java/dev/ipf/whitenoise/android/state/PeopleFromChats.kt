package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.withholdsPictures
import java.util.Locale

/**
 * Names everyone this chat makes known. Group rosters give the members. The roster of a direct chat often holds only
 * the active account, so the other person, the latest sender and whoever invited the user are named too.
 */
internal inline fun ChatListItem.forEachKnownPerson(note: (String) -> Unit) {
    memberSnapshot?.members?.forEach { note(it.memberIdHex) }
    otherMemberAccount?.let(note)
    latest?.sender?.let(note)
    group.welcomerAccountIdHex?.let(note)
}

/** Every loaded chat of [accountRef], the archived ones included, from the list that answers for its pictures. */
internal fun WhiteNoiseAppState.loadedChats(accountRef: String?): List<ChatListItem> {
    val list = attachedChatList.answering.forAccount(accountRef) ?: return emptyList()
    return list.items + list.archivedItems
}

/** Whether the user gave [person] a nickname or a photo, which is a reason of its own to show them. */
private fun WhiteNoiseAppState.hasOwnDetails(
    person: String,
    accountRef: String?,
): Boolean =
    contactNicknameFor(accountRef, person) != null ||
        contactDetails.privatePicture(person, accountRef) != null

/**
 * The pictures of someone the user looked up by name, key, code or link. They load whatever the chats say (#6279), so
 * only a place that shows the result of such a lookup may use this.
 */
internal object LookedUpPictures : PicturePermission {
    /** Every picture. */
    override fun allows(owner: String?): Boolean = true
}

/** Proves picture eligibility from the current retained row and roster even while list publication is deferred. */
internal fun ChatsController.retainedRecipientPictureEvidence(
    groupIdHex: String,
    person: String,
): Boolean {
    val row = chatRowsByGroup.pictureRow(chatRowKey(groupIdHex)) ?: return false
    val group = groupRecordsById[row.groupIdHex]
    val active = !row.archived && !row.withholdsPictures && group?.archived != true
    val roster = memberCacheByGroup[row.groupIdHex]
    val knowsPeer =
        if (roster == null) {
            row.groupIdHex !in invalidatedPictureRosters && row.directPeer.equals(person, ignoreCase = true)
        } else {
            roster.any { it.memberIdHex.equals(person, ignoreCase = true) }
        }
    val knows =
        row.lastSender.equals(person, ignoreCase = true) ||
            group?.welcomerAccountIdHex.equals(person, ignoreCase = true) ||
            knowsPeer
    return active && knows
}

/**
 * The permission for people who are shown without a chat of their own, which the whole app draws under unless a place
 * names another one (#6279). A picture needs a reason to load: it is of the user's own account, or of someone they
 * follow or gave a nickname or a photo, or one of the loaded chats of [accountRef] and [others] knows the person and
 * lets its pictures load. There is no reason for a person whom none of these chats knows. MDK also stores the profiles
 * of people from chats that are deleted, that the list has not loaded, or that belong to another account, so not
 * knowing someone can mean that they are from a chat the user left.
 *
 * Asking only reads what the app already holds. It never looks anyone up. [isBlocked] is for a list that does not leave
 * out the people the user blocked: nobody else's reason counts for them. A caller that owns a live chat selection
 * can set [usePublishedChats] to false and use [others] as its only chat evidence.
 */
internal class PeoplePictures(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String?,
    private val others: () -> List<ChatListItem> = noChats,
    private val isFollowed: (String) -> Boolean = nobody,
    private val isBlocked: (String) -> Boolean = nobody,
    private val knowsFromOtherChat: ((ChatListItem, String) -> Boolean)? = null,
    private val usePublishedChats: Boolean = true,
) : PicturePermission {
    /** Whether the user knows [owner] apart from the chats, or a chat that knows them lets their picture load. */
    override fun allows(owner: String?): Boolean {
        val person = owner?.personKey() ?: return false
        return appState.ownsProfile(person) || (!isBlocked(person) && hasReason(person))
    }

    /** Whether the user knows [person] in a way that lets their picture load. */
    private fun hasReason(person: String): Boolean =
        isFollowed(person) ||
            appState.hasOwnDetails(person, accountRef) ||
            aChatAllows(person)

    /** Whether one of the chats that know [person] may have its pictures requested right now. */
    private fun aChatAllows(person: String): Boolean {
        val loaded = if (usePublishedChats) appState.loadedChats(accountRef) else emptyList()
        return loaded.any { chat -> chatAllows(chat, person, fromOthers = false) } ||
            others().any { chat -> chatAllows(chat, person, fromOthers = true) }
    }

    private fun chatAllows(
        chat: ChatListItem,
        person: String,
        fromOthers: Boolean,
    ): Boolean {
        if (chat.group.withholdsPictures) return false
        val permission = ChatPictures(appState, accountRef, chat.group.groupIdHex)
        return if (fromOthers && knowsFromOtherChat != null) {
            knowsFromOtherChat.invoke(chat, person) && !permission.isWithheld()
        } else {
            chat.knows(person) && permission.allows(person)
        }
    }

    /** The same lists give the same permission, so a row that is drawn again keeps the picture it waits for. */
    override fun equals(other: Any?): Boolean =
        other is PeoplePictures &&
            other.appState === appState &&
            other.accountRef == accountRef &&
            other.others === others &&
            other.isFollowed == isFollowed &&
            other.isBlocked == isBlocked &&
            other.knowsFromOtherChat == knowsFromOtherChat &&
            other.usePublishedChats == usePublishedChats

    /** Only the account, because equal permissions share it. */
    override fun hashCode(): Int = accountRef.hashCode()
}

/**
 * Whether [person], in lower case, is one of [forEachKnownPerson], or the one MDK presents a direct chat as. That name
 * is there with the row, before the members are read.
 */
private fun ChatListItem.knows(person: String): Boolean {
    if (memberSnapshot?.foldedMemberIds?.contains(person) == true) return true
    if (presentationOtherMemberAccount?.personKey() == person) return true
    forEachKnownPerson { if (it.personKey() == person) return true }
    return false
}

/** Follows or blocks nobody, for a place that has read that already. */
private val nobody: (String) -> Boolean = { false }

/** No chats besides the loaded ones. */
private val noChats: () -> List<ChatListItem> = { emptyList() }

/** Account references compare trimmed and in lower case. */
private fun String.personKey(): String = trim().lowercase(Locale.ROOT)
