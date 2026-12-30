package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable

/** One agent that shares chats with the user. [mine] is the user's own mark and [chats] are recent first. */
@Immutable
internal data class AgentDirectoryEntry(
    val accountIdHex: String,
    val mine: Boolean,
    val chats: List<ChatListItem>,
) {
    /** The direct chats, newest first, where the agent reports whether it is running. A named pair is a group. */
    val directChatIds: List<String> get() = chats.filter { it.isDm() }.map { it.group.groupIdHex }

    /**
     * Whether the user knows this key: they marked it, or accepted a direct chat with it. [chats] are all chats, while
     * the lookalike check of other rows only sees the loaded part of the chat list.
     */
    val trusted: Boolean get() = mine || chats.any { it.isAcceptedDirectMessage() }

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
        chat
            .membersWith(viewer)
            .filter { known.contains(it) || mine.contains(it) }
            .forEach { agent -> byAgent.getOrPut(agent) { mutableListOf() } += chat }
    }
    return byAgent
        .map { (agent, shared) -> AgentDirectoryEntry(agent, mine.contains(agent), shared) }
        .sortedByDescending { it.mine }
}

/** Someone the user shares [groupIdHex] with, who may turn out to be an agent. */
internal data class AgentCandidate(
    val accountIdHex: String,
    val groupIdHex: String,
)

/**
 * The people in [chats] who are not yet [known] as agents, for a look at what they sent. The smallest chats lead,
 * because that is where agents usually are, then the newest. Nobody is left out, so an agent behind many people is
 * found as well.
 */
internal fun agentCandidates(
    chats: List<ChatListItem>,
    viewerHex: String?,
    known: KnownAgentAccounts,
): List<AgentCandidate> {
    val viewer = normalizedLowerHex(viewerHex) ?: return emptyList()
    return chats
        .distinctBy { it.group.groupIdHex.lowercase() }
        .map { it.group.groupIdHex to it.membersWith(viewer) }
        .sortedBy { (_, others) -> others.size }
        .asSequence()
        .flatMap { (group, others) -> others.asSequence().map { AgentCandidate(it, group) } }
        .filterNot { known.contains(it.accountIdHex) }
        .toList()
}

/** Everyone else in this chat, or nobody while its members are unread or when [viewer] is not in it. */
private fun ChatListItem.membersWith(viewer: String): List<String> {
    val members = memberSnapshot?.foldedMemberIds.orEmpty()
    val joined = !group.pendingConfirmation && !removedFromGroup(viewer) && viewer in members
    return if (joined) members.filter { it != viewer } else emptyList()
}
