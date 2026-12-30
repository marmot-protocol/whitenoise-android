package dev.ipf.whitenoise.android.state

/**
 * The joined chats the agents in Settings are worked out from: the loaded ones and the others in [accountWide]. A
 * direct chat with someone the user blocked is left out. Forwarding also holds back every direct chat while the block
 * list cannot be read. Here those stay, because an agent that is only in a direct chat would be missing without a word.
 */
internal fun ChatsController.agentDirectoryChats(accountWide: AccountWideForwardTargets?): List<ChatListItem> {
    val accountId = projectionAccountIdHex()
    val loaded = currentProjectedItems().filter { isEligibleForwardTarget(it, accountId, isDmPeerKnownBlocked(it)) }
    return mergeForwardTargets(sortChatListItems(loaded), accountWide?.items(dmPeerBlocked = ::isDmPeerKnownBlocked))
}

/** Whether [item] is a direct chat with someone the bound account is known to block. */
private fun ChatsController.isDmPeerKnownBlocked(item: ChatListItem): Boolean {
    val blocks = appState.runtimeMirrors.blocks
    val peer = item.otherMemberAccount?.takeIf { item.isDm() && blocks.accountRef == boundAccountRef }
    return peer != null && blocks.isBlocked(peer)
}
