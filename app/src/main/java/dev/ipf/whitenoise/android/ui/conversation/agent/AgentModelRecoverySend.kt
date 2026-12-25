package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentRequestProgress

/**
 * True when accepting [selected]'s current model leads to the held draft being sent without another tap: the Send held
 * for it would still go out from [composer] to the draft's [mentions] and [recipients], and no other recipient is
 * unconfirmed. A pending recipient or one in a running turn settles on its own, so the draft goes out once it does.
 * Null [mentions] means the draft isn't parsed yet.
 */
internal fun AgentRequestProgress.recoverySends(
    selected: AgentModelChange,
    composer: Any,
    mentions: Set<String>?,
    recipients: List<AgentModelChange>,
): Boolean {
    if (mentions == null) return false
    val draft = AgentModelPromptChoices(mentions, recipients)
    val othersSettle =
        recipients.none { it.status == AgentModelChangeStatus.Unconfirmed && !it.samePromptChoice(selected) }
    return othersSettle && heldSend.sends(selected, composer, draft)
}
