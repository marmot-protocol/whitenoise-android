package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.core.withholdsPictures
import java.util.Locale

/**
 * Tracks groups whose chat-list row optimistically projected `pendingConfirmation = false` during an in-flight
 * or awaiting-authority Join before positive native confirmation settled.
 */
internal class UnconfirmedInviteJoinTracker {
    private val lock = Any()

    @Volatile
    private var snapshot: Map<String, Set<String>> = emptyMap()
    private var composeState by mutableStateOf<Map<String, Set<String>>>(emptyMap())

    /** Whether [groupIdHex] under [accountRef] still awaits positive confirmation for a local Join projection. */
    fun isUnconfirmed(
        accountRef: String?,
        groupIdHex: String,
    ): Boolean {
        val owner = accountRef ?: return false
        val key = groupIdHex.lowercase(Locale.ROOT)
        val current = composeState.let { snapshot }
        return current[owner]?.contains(key) == true
    }

    /** Records or clears the unconfirmed Join state for [groupIdHex] under [accountRef]. */
    fun setUnconfirmed(
        accountRef: String?,
        groupIdHex: String,
        unconfirmed: Boolean,
    ) {
        val owner = accountRef ?: return
        val key = groupIdHex.lowercase(Locale.ROOT)
        val updated =
            synchronized(lock) {
                val existing = snapshot[owner].orEmpty()
                val nextGroups = if (unconfirmed) existing + key else existing - key
                if (nextGroups == existing) return
                val nextMap = if (nextGroups.isEmpty()) snapshot - owner else snapshot + (owner to nextGroups)
                snapshot = nextMap
                nextMap
            }
        Snapshot.withMutableSnapshot { composeState = updated }
    }
}

/**
 * Shared remote avatar-fetch eligibility for a chat-list row across rendering, speculative notification
 * prewarming, and deferred prewarm admission.
 */
internal data class ChatListAvatarFetchEligibility(
    val picturesWithheld: Boolean,
    val peerBlocked: Boolean,
) {
    /** Whether remote fetches for the conversation's own/peer avatar are allowed. */
    val allowConversationRemoteFetch: Boolean get() = !picturesWithheld && !peerBlocked
}

/**
 * Evaluates whether [item] may trigger remote avatar fetches under [accountRef]'s live block-list state:
 * fails closed for pending invites, chats the user has left or was removed from, unresolved confirmation snapshots,
 * unconfirmed optimistic or awaiting-authority Joins, blocked DM peers, and unavailable or unresolved block-list state.
 */
internal fun BlockListMirror.chatListAvatarFetchEligibility(
    item: ChatListItem,
    accountRef: String?,
    unconfirmedInviteJoin: Boolean = false,
): ChatListAvatarFetchEligibility {
    val picturesWithheld =
        item.group.withholdsPictures ||
            item.inviteConfirmationUnresolved ||
            unconfirmedInviteJoin
    val peerBlocked = item.isDm() && isBlockedOrUnresolved(accountRef, item.avatarAccount)
    return ChatListAvatarFetchEligibility(
        picturesWithheld = picturesWithheld,
        peerBlocked = peerBlocked,
    )
}

/**
 * Evaluates chat-list remote avatar-fetch eligibility for [item] under [accountRef], including any in-flight
 * optimistic or awaiting-authority Join that projected `pendingConfirmation = false` before confirmation.
 */
internal fun WhiteNoiseAppState.chatListAvatarFetchEligibility(
    item: ChatListItem,
    accountRef: String?,
): ChatListAvatarFetchEligibility {
    val unconfirmed = attachedChatList.unconfirmedInviteJoins.isUnconfirmed(accountRef, item.group.groupIdHex)
    return runtimeMirrors.blocks.chatListAvatarFetchEligibility(
        item = item,
        accountRef = accountRef,
        unconfirmedInviteJoin = unconfirmed,
    )
}

/** Looks up the live projected row for [groupIdHex] when present so deferred prewarms recheck live state. */
internal fun ChatsController.currentChatListItemForPreWarm(groupIdHex: String): ChatListItem? =
    items.firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }
        ?: archivedItems.firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }

/** True when [item] is a DM whose authoritative roster peer is blocked or unresolved under [blocks] (#5131). */
internal fun ChatsController.isForwardTargetDmPeerBlocked(
    item: ChatListItem,
    blocks: BlockListMirror = appState.runtimeMirrors.blocks,
): Boolean {
    if (!item.isDm()) return false
    val peer = item.otherMemberAccount?.takeIf(String::isNotBlank)
    return if (peer != null) {
        blocks.isBlockedOrUnresolved(boundAccountRef, peer)
    } else {
        blocks.isBlockedOrUnresolved(boundAccountRef, null) || blocks.users.isNotEmpty()
    }
}
