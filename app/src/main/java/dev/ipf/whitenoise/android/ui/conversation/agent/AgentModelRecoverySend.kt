package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentRequestProgress

/**
 * True when accepting [selected]'s current model also sends the draft: a Send is held for that exact choice and draft,
 * and every other recipient of the draft already lets the prompt go.
 */
internal fun AgentRequestProgress.recoverySends(
    selected: AgentModelChange,
    recipients: List<AgentModelChange>,
    sessions: Map<String, AgentSelectorRead>,
    allowFollowUp: Boolean,
): Boolean {
    if (selected !in recipients || !heldSend.sends(selected)) return false
    return recipients.all {
        it == selected || it.allowsPrompt(sessions[it.target.agent.lowercase()]?.modelSession(), allowFollowUp)
    }
}
