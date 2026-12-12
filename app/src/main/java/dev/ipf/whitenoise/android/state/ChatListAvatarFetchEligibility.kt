package dev.ipf.whitenoise.android.state

/**
 * Shared remote avatar-fetch eligibility for a chat-list row across rendering, speculative notification
 * prewarming, and deferred prewarm admission.
 */
internal data class ChatListAvatarFetchEligibility(
    val pendingInvite: Boolean,
    val peerBlocked: Boolean,
) {
    /** Whether remote fetches for the conversation's own/peer avatar are allowed. */
    val allowConversationRemoteFetch: Boolean get() = !pendingInvite && !peerBlocked
}

/**
 * Evaluates whether [item] may trigger remote avatar fetches under [accountRef]'s live block-list state:
 * fails closed for pending invites, unresolved confirmation snapshots, blocked DM peers, and unavailable or
 * unresolved block-list state.
 */
internal fun BlockListMirror.chatListAvatarFetchEligibility(
    item: ChatListItem,
    accountRef: String?,
): ChatListAvatarFetchEligibility {
    val pendingInvite = item.group.pendingConfirmation || item.inviteConfirmationUnresolved
    val peerBlocked = item.isDm() && isBlockedOrUnresolved(accountRef, item.avatarAccount)
    return ChatListAvatarFetchEligibility(
        pendingInvite = pendingInvite,
        peerBlocked = peerBlocked,
    )
}

/** Looks up the live projected row for [groupIdHex] when present so deferred prewarms recheck live state. */
internal fun ChatsController.currentChatListItemForPreWarm(groupIdHex: String): ChatListItem? =
    items.firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }
        ?: archivedItems.firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }

/** True when [item] is a DM whose authoritative roster peer is blocked or unresolved (#5131). */
internal fun ChatsController.isForwardTargetDmPeerBlocked(item: ChatListItem): Boolean {
    if (!item.isDm()) return false
    val blocks = appState.runtimeMirrors.blocks
    val peer = item.otherMemberAccount?.takeIf(String::isNotBlank)
    return if (peer != null) {
        blocks.isBlockedOrUnresolved(boundAccountRef, peer)
    } else {
        blocks.isBlockedOrUnresolved(boundAccountRef, null) || blocks.users.isNotEmpty()
    }
}
