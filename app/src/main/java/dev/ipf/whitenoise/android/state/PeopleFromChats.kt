package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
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

/** What the user's chats say about each person's picture, by account in lower case. */
internal typealias KnownPeople = Map<String, RecipientSearch.KnownFromChats>

/**
 * Everyone [accountRef] knows from [chats], with what those chats say about their picture (#6279):
 * it is withheld while every one of them withholds its own.
 */
internal fun WhiteNoiseAppState.peopleKnownFrom(
    chats: List<ChatListItem>,
    accountRef: String? = activeAccountRef,
): KnownPeople {
    val people = HashMap<String, RecipientSearch.KnownFromChats>()
    chats.forEach { chat ->
        val withheld = chatListAvatarFetchEligibility(chat, accountRef).picturesWithheld
        val mark = RecipientSearch.KnownFromChats(chat.group.groupIdHex.takeIf { withheld })
        chat.forEachKnownPerson { person ->
            val key = person.personKey()
            if (withheld) people.putIfAbsent(key, mark) else people[key] = mark
        }
    }
    return people
}

/**
 * This list with everyone marked whom the active account knows only from chats, as [known] says. A person the user
 * follows, looked up, or gave a nickname or a photo of their own keeps no mark.
 */
internal fun List<RecipientSearch.Candidate>.markedWith(
    known: KnownPeople,
    appState: WhiteNoiseAppState,
    isFollowed: (String) -> Boolean,
): List<RecipientSearch.Candidate> =
    map { person ->
        val key = person.accountIdHex.personKey()
        val otherwiseKnown = person.isLookedUp || person.isFollowing
        val mark = appState.markOf(key, known, isFollowed).takeUnless { otherwiseKnown }
        if (mark == person.knownFromChats) person else person.copy(knownFromChats = mark)
    }

/** What the chats say about [person], or null for someone the user follows or gave a nickname or a photo. */
internal fun WhiteNoiseAppState.markOf(
    person: String,
    known: KnownPeople,
    isFollowed: (String) -> Boolean,
    accountRef: String? = activeAccountRef,
): RecipientSearch.KnownFromChats? {
    val key = person.personKey()
    return known[key].takeUnless { isFollowed(key) || hasOwnDetails(key, accountRef) }
}

/** Whether the user gave [person] a nickname or a photo, which is a reason of its own to show them. */
private fun WhiteNoiseAppState.hasOwnDetails(
    person: String,
    accountRef: String?,
): Boolean =
    contactNicknameFor(accountRef, person) != null ||
        PrivateContactAvatarLoader.isPrivate(contactAvatarSource(person, accountRef))

/** The permission for [candidate]'s picture, or null when the place that lists them decides. */
internal fun WhiteNoiseAppState.picturesOf(candidate: RecipientSearch.Candidate): PicturePermission? =
    when {
        candidate.knownFromChats != null -> picturesOfPeopleIn(emptyList())
        candidate.isLookedUp -> LookedUpPictures
        else -> null
    }

/** The permission for people of [chats], which can hold more than the loaded ones. */
internal fun WhiteNoiseAppState.picturesOfPeopleIn(
    chats: List<ChatListItem>,
    accountRef: String? = activeAccountRef,
    isFollowed: (String) -> Boolean = nobody,
): PicturePermission =
    PeoplePictures(
        appState = this,
        accountRef = accountRef,
        others = chats,
        strangers = false,
        isFollowed = isFollowed,
    )

/**
 * The pictures of someone the user looked up by name, key, code or link. They load whatever the chats say (#6279), so
 * only a place that shows the result of such a lookup may use this.
 */
internal object LookedUpPictures : PicturePermission {
    /** Every picture. */
    override fun allows(owner: String?): Boolean = true
}

/**
 * The permission for people who are shown without a chat of their own, which the whole app draws under unless a place
 * names another one (#6279). The user's own accounts load, and so does anyone they follow or gave a nickname or a
 * photo. For everyone else the loaded chats of [accountRef] and [others] decide, and one that lets its pictures load is
 * enough. [strangers] is the answer for a person whom none of these chats knows, and it is no in a list that was made
 * from chats, because the chat can be gone by now.
 */
internal class PeoplePictures(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String?,
    private val others: List<ChatListItem> = emptyList(),
    private val strangers: Boolean = true,
    private val isFollowed: (String) -> Boolean = nobody,
) : PicturePermission {
    /** Whether the user knows [owner] apart from the chats, or a chat that knows them lets their picture load. */
    override fun allows(owner: String?): Boolean {
        if (owner == null) return strangers
        return appState.ownsProfile(owner) ||
            isFollowed(owner.personKey()) ||
            appState.hasOwnDetails(owner, accountRef) ||
            chatsAllow(owner)
    }

    /** Whether one of the chats that know [owner] may have its pictures requested right now. */
    private fun chatsAllow(owner: String): Boolean {
        var known = false
        (appState.loadedChats(accountRef) + others).forEach { chat ->
            if (!chat.knows(owner)) return@forEach
            known = true
            val chatPictures = ChatPictures(appState, accountRef, chat.group.groupIdHex)
            if (!chat.group.withholdsPictures && chatPictures.allows(owner)) return true
        }
        return strangers && !known
    }

    /** The same lists give the same permission, so a row that is drawn again keeps the picture it waits for. */
    override fun equals(other: Any?): Boolean =
        other is PeoplePictures &&
            other.appState === appState &&
            other.accountRef == accountRef &&
            other.others === others &&
            other.strangers == strangers &&
            other.isFollowed == isFollowed

    /** Only the account, because equal permissions share it. */
    override fun hashCode(): Int = accountRef.hashCode()
}

/** Whether [person] is one of [forEachKnownPerson]. */
private fun ChatListItem.knows(person: String): Boolean {
    forEachKnownPerson { if (it.trim().equals(person, ignoreCase = true)) return true }
    return false
}

/** Follows nobody, for a place that has read whom the user follows already. */
private val nobody: (String) -> Boolean = { false }

/** Account references compare trimmed and in lower case. */
private fun String.personKey(): String = trim().lowercase(Locale.ROOT)
