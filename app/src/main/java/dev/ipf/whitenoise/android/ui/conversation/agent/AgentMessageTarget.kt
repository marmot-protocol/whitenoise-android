package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * The agent the viewer's messages go to in a group chat, picked in the composer's agent menu. Agents in a group hear
 * only messages that mention them or reply to them, so each typed message is sent with the agent's mention first. It
 * lasts while the chat is open; nothing is stored and nothing reaches the group until a message is sent.
 */
@Stable
internal class AgentMessageTarget {
    var agent by mutableStateOf<TargetAgent?>(null)
        private set

    fun targets(pubkeyHex: String): Boolean = agent?.pubkeyHex.equals(pubkeyHex, ignoreCase = true)

    /** Picks the agent, or clears the choice when it is already picked. */
    fun toggle(
        pubkeyHex: String,
        npub: String,
    ) {
        agent = if (targets(pubkeyHex) || npub.isBlank()) null else TargetAgent(pubkeyHex, npub)
    }

    fun clear() {
        agent = null
    }
}

/** The picked agent's key and the npub its mention is written with. */
@Immutable
internal data class TargetAgent(
    val pubkeyHex: String,
    val npub: String,
)

/**
 * [text] as sent from the composer: with the targeted agent's mention first in a group chat. An edit, a direct chat, or
 * an agent no longer among the chat's known agents leaves the text as typed.
 */
internal fun ConversationAgentActivity?.addressed(
    controller: ConversationController,
    text: String,
): String {
    val agent = this?.messageTarget?.agent
    val group = !controller.isDirectConversation && controller.editingMessageId == null
    val known = this?.knownAgents.orEmpty().any { it.equals(agent?.pubkeyHex, ignoreCase = true) }
    return if (agent != null && group && known) addressedToAgent(text, agent.npub) else text
}

/**
 * The agents a chat has shown so far plus those in the loaded [window]. A history jump that loads only other agents
 * keeps the earlier ones, so a picked agent stays a known target.
 */
internal fun seenAgents(
    seen: List<String>,
    window: List<String>,
): List<String> = (seen + window).distinct()
