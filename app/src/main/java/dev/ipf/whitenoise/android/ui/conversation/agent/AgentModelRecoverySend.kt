package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentRequestProgress

/**
 * True when accepting [selected]'s current model leads to the held draft being sent without another tap: the Send held
 * for it would go out from [composer] now, by the check the release makes, and no other of the draft's [recipients] is
 * unconfirmed. A pending recipient or one in a running turn settles on its own, so the draft goes out once it does.
 */
internal fun AgentRequestProgress.recoverySends(
    selected: AgentModelChange,
    composer: Any,
    recipients: List<AgentModelChange>,
): Boolean {
    val othersSettle =
        recipients.none { it.status == AgentModelChangeStatus.Unconfirmed && !it.samePromptChoice(selected) }
    return othersSettle && heldSend.sends(selected, composer)
}
