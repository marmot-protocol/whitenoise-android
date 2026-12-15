package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind

/** Whether a turn line opens: only a failed turn with a diagnostic, so a bare failure shows no empty disclosure. */
internal fun agentTurnExpandable(item: AgentItem): Boolean {
    val failedTurn = item.body is AgentItemBody.Turn && item.state == AgentItemState.Failed
    return failedTurn && item.text.isNotBlank()
}

/**
 * What Copy details puts on the clipboard: the diagnostic of a failed turn, an error or a warning, whole and with its
 * line breaks. Labels, codes and event metadata stay out. Null when there is no diagnostic, so no empty action shows.
 */
internal fun agentDiagnosticCopyText(item: AgentItem): String? {
    val diagnostic =
        when (val body = item.body) {
            is AgentItemBody.Turn -> item.state == AgentItemState.Failed
            is AgentItemBody.Error -> true
            is AgentItemBody.Notice -> body.kind == AgentNoticeKind.Warning
            else -> false
        }
    return item.text.trim().takeIf { diagnostic && it.isNotEmpty() }
}
