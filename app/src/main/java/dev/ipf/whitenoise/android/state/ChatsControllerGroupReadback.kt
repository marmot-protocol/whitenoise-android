package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupDetailsFfi

/**
 * One read of a group whose answer the chat list is to show. It remembers what [chats] knew when the read began, and
 * [accepts] tells afterwards whether that still holds. Close it when the read is over.
 *
 * An update of the group takes its people from the list, which shows that they changed. A list that holds none has
 * nothing to give up. So the group is claimed then, like for any other read of its people, because an update of a
 * claimed group advances the list's member lifetime.
 */
internal class ListedGroupRead(
    private val chats: ChatsController,
    private val groupIdHex: String,
) : AutoCloseable {
    private val binding = chats.bindEpoch
    private val lifetime = chats.memberCacheEpoch
    private val record = chats.groupRecordsById[groupIdHex]
    private val people = chats.memberCacheByGroup[groupIdHex]
    private val claims =
        chats.memberFetches.run {
            val claimed = listOf(groupIdHex).filter { people == null && !isInFlight(it) }
            markInFlight(claimed)
            claimsOf(claimed)
        }

    private var overtaken = false

    /** Whether the list is still bound to the same visit and has heard nothing about the group since the read began. */
    fun accepts(): Boolean {
        val unchanged =
            chats.isActiveBindEpoch(binding) &&
                chats.groupRecordsById[groupIdHex] == record &&
                holdsSamePeople()
        overtaken = !unchanged
        return unchanged
    }

    /** The people are the same list as before, or still none without an update in between. */
    private fun holdsSamePeople(): Boolean =
        chats.memberCacheByGroup[groupIdHex] === people &&
            (people != null || chats.memberCacheLifetime.isCurrent(lifetime))

    /**
     * Gives an own claim back. When the list holds no people by then, it reads them itself, and also when it did not
     * accept the answer, because whatever it heard instead need not have said that the people changed.
     */
    override fun close() {
        // Compared by claim, not by epoch: a rebind that keeps the loaded chats keeps their claims as well.
        val held = chats.memberFetches.claimsOf(claims.keys)
        val own = claims.keys.filter { held[it] === claims[it] }
        chats.memberFetches.finishInFlight(own, read = groupIdHex in chats.memberCacheByGroup)
        if (overtaken) chats.invalidateMemberCacheForGroup(groupIdHex)
        chats.memberFetches.schedulePendingMemberFetches(listOf(groupIdHex))
    }
}

/**
 * Reads [groupIdHex] again for a page outside its chat, after a change that ended without a reply. The chat list shows
 * the answer unless it learned something newer meanwhile. Returns the last answer, or null when there is none or
 * [stillCurrent] is no longer true.
 */
internal suspend fun WhiteNoiseAppState.readGroupBackForProfile(
    accountRef: String,
    groupIdHex: String,
    stillCurrent: () -> Boolean,
): GroupDetailsFfi? {
    if (!stillCurrent()) return null
    val read: suspend () -> GroupDetailsFfi? = {
        runCatchingCancellable { marmotIo { groupDetails(accountRef, groupIdHex) } }
            .getOrNull()
            ?.takeIf { stillCurrent() }
    }
    val chats = attachedChatList.forAccount(accountRef) ?: return read()
    return chats.listGroupReadback(accountRef, groupIdHex, retry = true, read)
}

/** Lists what [read] returns. An answer that was overtaken is dropped, and with [retry] the group is read once more. */
private suspend fun ChatsController.listGroupReadback(
    account: String,
    groupIdHex: String,
    retry: Boolean,
    read: suspend () -> GroupDetailsFfi?,
): GroupDetailsFfi? {
    var overtaken = false
    val answer =
        ListedGroupRead(this, groupIdHex).use { listing ->
            read()?.also { details ->
                overtaken = !listing.accepts()
                if (!overtaken) applyProfileGroupDetails(account, details)
            }
        }
    return if (overtaken && retry) listGroupReadback(account, groupIdHex, retry = false, read) ?: answer else answer
}
