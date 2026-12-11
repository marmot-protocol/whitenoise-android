package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences

/**
 * The agent the viewer's messages go to in a group chat, picked in the composer's agent menu. Agents in a group hear
 * only messages that mention them or reply to them, so each typed message is sent with the agent's mention first. The
 * choice persists per chat on this device until cleared, switched to another agent, or the agent leaves the group;
 * nothing reaches the group until a message is sent.
 */
@Stable
internal class AgentMessageTarget(
    initial: TargetAgent? = null,
    private val onChange: (TargetAgent?) -> Unit = {},
) {
    /** The picked agent, or null while messages are sent as typed. */
    var agent by mutableStateOf(initial)
        private set

    /** Whether [pubkeyHex] is the picked agent, in any case. */
    fun targets(pubkeyHex: String): Boolean = agent?.pubkeyHex.equals(pubkeyHex, ignoreCase = true)

    /** Picks the agent, or clears the choice when it is already picked. */
    fun toggle(
        pubkeyHex: String,
        npub: String,
    ) {
        val next = if (targets(pubkeyHex) || npub.isBlank()) null else TargetAgent(pubkeyHex, npub)
        if (next != agent) {
            agent = next
            onChange(next)
        }
    }

    /** Drops the choice, so messages are sent as typed again. */
    fun clear() {
        if (agent != null) {
            agent = null
            onChange(null)
        }
    }
}

/**
 * Remembers the chat's persisted [AgentMessageTarget] for [controller] and clears it automatically if the targeted
 * agent leaves the group once the roster is loaded. Direct chats never hold a target.
 */
@Composable
internal fun rememberAgentMessageTarget(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): AgentMessageTarget {
    val target =
        remember(appState, controller) {
            val storedHex =
                if (controller.isDirectConversation) {
                    null
                } else {
                    appState.agentMessageTargetPreferences.targetPubkeyHex(
                        controller.conversationAccountRef,
                        controller.group.groupIdHex,
                    )
                }
            val initial =
                storedHex?.let { hex ->
                    appState.npubForDisplay(hex).takeIf { it.isNotBlank() }?.let { TargetAgent(hex, it) }
                }
            AgentMessageTarget(initial = initial) { updated ->
                if (!controller.isDirectConversation) {
                    appState.agentMessageTargetPreferences.updateTarget(
                        controller.conversationAccountRef,
                        controller.group.groupIdHex,
                        updated?.pubkeyHex,
                    )
                }
            }
        }
    val memberIds = remember(controller.presentedMembers) { controller.presentedMembers.map { it.memberIdHex } }
    if (shouldClearDepartedTarget(target.agent?.pubkeyHex, controller.membersLoaded, memberIds)) {
        SideEffect { target.clear() }
    }
    return target
}

/** True when a targeted agent is missing from a loaded, non-empty group roster. */
internal fun shouldClearDepartedTarget(
    targetPubkeyHex: String?,
    membersLoaded: Boolean,
    memberIdsHex: List<String>,
): Boolean =
    targetPubkeyHex != null &&
        membersLoaded &&
        memberIdsHex.isNotEmpty() &&
        memberIdsHex.none { it.equals(targetPubkeyHex, ignoreCase = true) }

/** The picked agent's key and the npub its mention is written with. */
@Immutable
internal data class TargetAgent(
    val pubkeyHex: String,
    val npub: String,
)

/**
 * [text] as sent from the composer: with the targeted agent's mention first in a group chat. An edit or a direct chat
 * leaves the text as typed. Any agent the menu offers can be targeted, including one seen only in another member's
 * activity, so the mention does not depend on the agent having posted.
 */
internal fun ConversationAgentActivity?.addressed(
    controller: ConversationController,
    text: String,
): String {
    val agent = this?.messageTarget?.agent
    val group = !controller.isDirectConversation && controller.editingMessageId == null
    return if (agent != null && group) addressedToAgent(text, agent.npub) else text
}

/**
 * The agents a chat has shown so far plus those in the loaded [window]. A history jump that loads only other agents
 * keeps the earlier ones, so a picked agent stays a known target.
 */
internal fun seenAgents(
    seen: List<String>,
    window: List<String>,
): List<String> = (seen + window).distinct()
