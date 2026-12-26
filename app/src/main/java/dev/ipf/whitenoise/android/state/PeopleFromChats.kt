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

/** Every loaded chat of [accountRef], the archived ones included. */
internal fun WhiteNoiseAppState.loadedChats(accountRef: String?): List<ChatListItem> =
    attachedChatList.forAccount(accountRef)?.let { it.items + it.archivedItems }.orEmpty()

/** What the user's chats say about each person's picture, by account in lower case. */
internal typealias KnownPeople = Map<String, RecipientSearch.KnownFromChats>

/**
 * Everyone the active account knows from [chats], with what those chats say about their picture (#6279):
 * it is withheld while every one of them withholds its own.
 */
internal fun WhiteNoiseAppState.peopleKnownFrom(chats: List<ChatListItem>): KnownPeople {
    val account = activeAccountRef
    val people = HashMap<String, RecipientSearch.KnownFromChats>()
    chats.forEach { chat ->
        val withheld = chatListAvatarFetchEligibility(chat, account).picturesWithheld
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
        val otherwiseKnown = person.isLookedUp || person.isFollowing || isFollowed(key)
        val mark = known[key].takeUnless { otherwiseKnown || appState.hasOwnDetails(person.accountIdHex) }
        if (mark == person.knownFromChats) person else person.copy(knownFromChats = mark)
    }

/** Whether the user gave [person] a nickname or a photo, which is a reason of its own to show them. */
private fun WhiteNoiseAppState.hasOwnDetails(person: String): Boolean =
    contactNicknameFor(activeAccountRef, person) != null ||
        PrivateContactAvatarLoader.isPrivate(contactAvatarSource(person, activeAccountRef))

/** The permission for [candidate]'s picture, or null when the chats have no say in it. */
internal fun WhiteNoiseAppState.picturesOf(candidate: RecipientSearch.Candidate): PicturePermission? =
    candidate.knownFromChats?.let { KnownPeoplePictures(this, activeAccountRef, emptyList()) }

/** The permission for people of [chats], which can hold more than the loaded ones. */
internal fun WhiteNoiseAppState.picturesOfPeopleIn(chats: List<ChatListItem>): PicturePermission =
    KnownPeoplePictures(
        appState = this,
        accountRef = activeAccountRef,
        others = chats,
    )

/**
 * The permission for people the user knows only from the loaded chats of [accountRef] and from [others]. One chat that
 * lets its pictures load is enough. Someone who is in none of them any more has no such chat.
 */
private class KnownPeoplePictures(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String?,
    private val others: List<ChatListItem>,
) : PicturePermission {
    /** Whether any chat that knows [owner] lets their picture load. */
    override fun allows(owner: String?): Boolean {
        if (owner == null) return false
        return vouches(appState.loadedChats(accountRef), owner) || vouches(others, owner)
    }

    /** Whether [owner] is in one of [chats] whose pictures may be requested right now. */
    private fun vouches(
        chats: List<ChatListItem>,
        owner: String,
    ): Boolean =
        chats.any { chat ->
            chat.knows(owner) &&
                (chats !== others || !chat.group.withholdsPictures) &&
                ChatPictures(appState, accountRef, chat.group.groupIdHex).allows(owner)
        }

    /** The same lists give the same permission, so a row that is drawn again keeps the picture it waits for. */
    override fun equals(other: Any?): Boolean =
        other is KnownPeoplePictures &&
            other.appState === appState &&
            other.accountRef == accountRef &&
            other.others === others

    /** Only the account, because equal permissions share it. */
    override fun hashCode(): Int = accountRef.hashCode()
}

/** Whether [person] is one of [forEachKnownPerson]. */
private fun ChatListItem.knows(person: String): Boolean {
    forEachKnownPerson { if (it.trim().equals(person, ignoreCase = true)) return true }
    return false
}

/** Account references compare trimmed and in lower case. */
private fun String.personKey(): String = trim().lowercase(Locale.ROOT)
