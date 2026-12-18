package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.state.AGENT_ANSWERS_SETTING_ID
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentControllerTargetHex

/**
 * The empty composer's hint in a group whose agents answer only messages that mention them or reply to them: names the
 * agent when one such agent is in reach, or says to mention one when there are several. Null keeps the usual hint.
 */
@Composable
internal fun agentComposerHint(
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    agents: List<AgentSelectorSlot>,
): String? {
    val saved = activity?.messageTarget?.pubkeyHex
    val showingTarget = saved != null && controller.appState.currentControllerTargetHex(controller) != null
    if (activity == null || controller.isDirectConversation || showingTarget) return null
    val memberKeys = controller.members.map { it.memberIdHex }
    return agentComposerHint(
        agents = agents,
        viewerHex = controller.conversationAccountIdHex,
        replyingToSender = controller.replyingTo?.sender,
        departed = { shouldClearDepartedTarget(it, controller.membersLoaded, memberKeys) },
        nameOf = { key -> controller.appState.displayNameForAccount(controller.conversationAccountRef, key) },
    )
}

/**
 * Formats the empty composer's mention hint through the real string resources for [agents] in a group chat.
 * Shared by the live conversation route and screenshot fixtures so wording and logic stay aligned (#5374).
 */
@Composable
internal fun agentComposerHint(
    agents: List<AgentSelectorSlot>,
    viewerHex: String?,
    replyingToSender: String? = null,
    departed: (String) -> Boolean = { false },
    nameOf: (String) -> String,
): String? {
    val waiting = agentsAwaitingMention(agents, viewerHex, replyingToSender, departed)
    return when (waiting.size) {
        0 -> null
        1 -> stringResource(R.string.composer_hint_mention_agent, nameOf(waiting.single()))
        else -> stringResource(R.string.composer_hint_mention_agents)
    }
}

/**
 * The keys of [agents] in a group that a plain message would not reach: each has a read session that answers only
 * mentions and replies, lets the viewer prompt it, is still in the group, and is not the sender of the message the
 * viewer replies to.
 */
internal fun agentsAwaitingMention(
    agents: List<AgentSelectorSlot>,
    viewerHex: String?,
    replyingToSender: String?,
    departed: (String) -> Boolean,
): List<String> =
    agents.mapNotNull { slot ->
        val body = slot.agent?.overview?.body ?: return@mapNotNull null
        val repliedTo = replyingToSender.equals(slot.pubkeyHex, ignoreCase = true)
        val mayPrompt = body.rights.allowsPrompt(viewerHex)
        slot.pubkeyHex.takeIf { body.answersOnlyAddressed && mayPrompt && !repliedTo && !departed(it) }
    }

/**
 * Whether the session answers only messages that mention the agent or reply to it. A session that names no choice
 * predates the setting and answers that way, and `default` is the connector's own default of mentions and replies
 * unless its operator changed it. Only `every_message`, or a value this app does not know, turns the hint off. The
 * send hold's `answersUnaddressed` reads `default` the cautious way instead, because a wrong guess there sends an
 * unwanted reply, while a wrong guess here only suggests a mention the agent did not need.
 */
internal val AgentItemBody.Session.answersOnlyAddressed: Boolean
    get() =
        when (settings.firstOrNull { it.id == AGENT_ANSWERS_SETTING_ID }?.value) {
            null, ANSWERS_MENTIONS, ANSWERS_DEFAULT -> true
            else -> false
        }

private const val ANSWERS_MENTIONS = "mentions"
private const val ANSWERS_DEFAULT = "default"
