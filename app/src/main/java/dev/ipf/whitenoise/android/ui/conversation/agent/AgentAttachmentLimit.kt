package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import dev.ipf.whitenoise.android.core.agent.AgentFilesIn
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.agentShortcutPinned
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ExplainAboveComposer
import dev.ipf.whitenoise.android.ui.conversation.composer.LocalComposerPlaceholder

/** The files an agent can read, with the name to show for it in the composer notice. */
@Immutable
internal data class AgentAttachmentLimit(
    val agentName: String,
    val filesIn: AgentFilesIn,
)

/**
 * Use the same live sessions for the toolbar and staged files, even when the Agent shortcut is unpinned. While the
 * shortcut is pinned, the empty composer also says how to reach agents that answer only mentions and replies.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerWithAgentFiles(
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    hasPendingAttachments: Boolean,
    content: @Composable (ComposerAgentSlot?, List<AgentAttachmentLimit>) -> Unit,
) {
    // An unpinned shortcut reads no sessions for the toolbar, and a pick made while pinned must not outlive it.
    val appState = controller.appState
    val pinned = appState.agentShortcutPinned(controller.conversationAccountRef, controller.group.groupIdHex)
    val known = if (pinned || hasPendingAttachments) activity?.knownAgents.orEmpty() else emptyList()
    if (!pinned && activity?.messageTarget?.agent != null) SideEffect { activity.messageTarget.clear() }
    val agents = rememberAgentSelectorAgents(appState, controller, known)
    val selector = rememberAgentComposerSelector(appState, controller, activity, if (pinned) agents else emptyList())
    val limits = if (hasPendingAttachments) controller.attachmentLimits(agents) else emptyList()
    val hint = agentComposerHint(controller, activity, if (pinned) agents else emptyList())
    CompositionLocalProvider(LocalComposerPlaceholder provides hint) {
        ExplainAboveComposer { content(selector, limits) }
    }
}

/** A session from history stops qualifying after its agent leaves the committed group roster. */
private fun ConversationController.attachmentLimits(agents: List<AgentSelectorSlot>): List<AgentAttachmentLimit> {
    val memberKeys = members.map { it.memberIdHex }
    return agents.mapNotNull { slot ->
        val capability =
            slot.agent
                ?.overview
                ?.body
                ?.filesIn
        val departed = shouldClearDepartedTarget(slot.pubkeyHex, membersLoaded, memberKeys)
        if (capability == null || capability == AgentFilesIn.Any || departed) {
            null
        } else {
            AgentAttachmentLimit(appState.displayNameForAccount(conversationAccountRef, slot.pubkeyHex), capability)
        }
    }
}
