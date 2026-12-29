package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable

/** One agent that shares chats with the user. [mine] is the user's own mark and [chats] are recent first. */
@Immutable
internal data class AgentDirectoryEntry(
    val accountIdHex: String,
    val mine: Boolean,
    val chats: List<ChatListItem>,
) {
    /** The newest chat that holds only the user and this agent, where an agent reports whether it is running. */
    val directChat: ChatListItem? get() = chats.firstOrNull { it.memberSnapshot?.memberCount == DIRECT_CHAT_MEMBERS }

    val chatIds: List<String> get() = chats.map { it.group.groupIdHex }
}

/**
 * The [known] agents and the user's own ones that are in a chat with [viewerHex] right now, the user's own first and
 * each part by its newest chat. Only member lists that were read count, so an agent that left every chat is not listed
 * whatever this device remembers of it. [chats] are recent first and may repeat a chat.
 */
internal fun agentDirectory(
    chats: List<ChatListItem>,
    viewerHex: String?,
    known: KnownAgentAccounts,
    mine: MyAgents,
): List<AgentDirectoryEntry> {
    val viewer = normalizedLowerHex(viewerHex) ?: return emptyList()
    val byAgent = LinkedHashMap<String, MutableList<ChatListItem>>()
    for (chat in chats.distinctBy { it.group.groupIdHex.lowercase() }) {
        val members = chat.memberSnapshot?.foldedMemberIds.orEmpty()
        val joined = !chat.group.pendingConfirmation && !chat.removedFromGroup(viewer) && viewer in members
        if (!joined) continue
        members
            .filter { it != viewer && (known.contains(it) || mine.contains(it)) }
            .forEach { agent -> byAgent.getOrPut(agent) { mutableListOf() } += chat }
    }
    return byAgent
        .map { (agent, shared) -> AgentDirectoryEntry(agent, mine.contains(agent), shared) }
        .sortedByDescending { it.mine }
}

private const val DIRECT_CHAT_MEMBERS = 2
