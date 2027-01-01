package dev.ipf.whitenoise.android.state

/**
 * The joined chats the agents in Settings are worked out from: the loaded ones and the others in [accountWide]. A
 * direct chat with someone the user blocked is left out. Forwarding also holds back every direct chat while the block
 * list cannot be read. Here those stay, because an agent that is only in a direct chat would be missing without a word.
 */
internal fun ChatsController.agentDirectoryChats(accountWide: AccountWideForwardTargets?): List<ChatListItem> {
    val accountId = projectionAccountIdHex()
    val blocked = { chat: ChatListItem -> appState.isDmPeerKnownBlocked(chat, boundAccountRef) }
    val loaded = currentProjectedItems().filter { isEligibleForwardTarget(it, accountId, blocked(it)) }
    return mergeForwardTargets(sortChatListItems(loaded), accountWide?.items(dmPeerBlocked = blocked))
}

/** Whether [item] is a direct chat with someone [accountRef] is known to block. */
internal fun WhiteNoiseAppState.isDmPeerKnownBlocked(
    item: ChatListItem,
    accountRef: String?,
): Boolean {
    val blocks = runtimeMirrors.blocks
    if (blocks.accountRef != accountRef || !item.isDirectByCurrentRoster()) return false
    return item.directMessagePeer()?.let { blocks.isBlocked(it) } == true
}
