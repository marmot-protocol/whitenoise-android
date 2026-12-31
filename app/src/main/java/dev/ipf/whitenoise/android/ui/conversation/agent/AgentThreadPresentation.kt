@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.isAgentOwnThreadMessage
import dev.ipf.whitenoise.android.core.agent.isAgentThreadRow
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody

internal val LocalOpenAgentThread = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** Opens Agent details for the given turn and its agent; null where a row has no chat sheet to open. */
internal val LocalOpenAgentDetails = staticCompositionLocalOf<((AgentItem) -> Unit)?> { null }

/**
 * Returns the task id whose thread a tapped agent-thread row belongs to, or null for other rows, reading the loaded
 * timeline only when ancestors or a held edit must be resolved.
 */
internal fun agentThreadDestination(
    row: TimelineMessageRecordFfi?,
    timeline: () -> List<TimelineMessage>,
): String? {
    val item = row?.takeIf { it.isAgentThreadRow() } ?: return null
    val placement = requireNotNull(item.thread)
    val needsAncestors = !item.hasAgentTaskParent() && placement.parentMessageIdHex != placement.rootMessageIdHex
    val known =
        if (item.agentItemFirstEventMissing || needsAncestors) {
            timeline().mapNotNull { it.projected }.associateBy { it.messageIdHex }
        } else {
            emptyMap()
        }
    return item.agentThreadTask(known)
}

/** Agent items and words point to a task. For people's replies, follow the loaded parent chain. */
internal fun TimelineMessageRecordFfi.agentThreadTask(rowsById: Map<String, TimelineMessageRecordFfi>): String? {
    val placement = thread ?: return null
    val root = placement.rootMessageIdHex
    return when {
        agentItemFirstEventMissing -> heldAgentTask(root, rowsById.values)
        hasAgentTaskParent() -> placement.parentMessageIdHex
        else -> taskAncestor(root, placement.parentMessageIdHex, rowsById)
    }
}

/** An edit can arrive before the original's parent tags. The producer still names its owning task. */
private fun TimelineMessageRecordFfi.heldAgentTask(
    root: String,
    rows: Collection<TimelineMessageRecordFfi>,
): String? {
    val itemId = tags.singleOrNull { it.values.firstOrNull() == "subagent" }?.values?.getOrNull(1) ?: return root
    return rows
        .firstOrNull { row ->
            row.sender == sender &&
                row.agentItem?.itemType == "task" &&
                row.agentItem?.itemId == itemId &&
                (row.messageIdHex == root || row.thread?.rootMessageIdHex == root)
        }?.messageIdHex
}

/**
 * Walks loaded parents toward `root` until it reaches an agent row and returns that row's task, or `root` itself, and
 * null when the chain leaves the loaded rows or loops.
 */
private fun TimelineMessageRecordFfi.taskAncestor(
    root: String,
    parent: String,
    rowsById: Map<String, TimelineMessageRecordFfi>,
): String? {
    val seen = hashSetOf(messageIdHex)
    var id = parent
    while (id != root && seen.add(id)) {
        val row = rowsById[id]
        val placement = row?.thread?.takeIf { it.rootMessageIdHex == root } ?: break
        if (row.hasAgentTaskParent() || row.agentItemFirstEventMissing) {
            return when {
                row.agentItem?.itemType == "task" -> id
                row.agentItemFirstEventMissing -> row.heldAgentTask(root, rowsById.values)
                else -> placement.parentMessageIdHex
            }
        }
        id = placement.parentMessageIdHex
    }
    return id.takeIf { it == root }
}

/** True for agent items and the agent's own thread messages, whose thread parent is their task. */
private fun TimelineMessageRecordFfi.hasAgentTaskParent(): Boolean = agentItem != null || isAgentOwnThreadMessage()

/** Button that opens the task's thread, rendered only where a thread opener is provided. */
@Composable
internal fun AgentThreadLink(taskId: String) {
    val open = LocalOpenAgentThread.current ?: return
    TextButton(onClick = { open(taskId) }) { Text(stringResource(R.string.agent_thread_open)) }
}

/** A thread message shown in the activity sheet as its sender's name above the Markdown body. */
@Composable
internal fun AgentThreadMessage(
    row: TimelineMessageRecordFfi,
    senderName: String,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            senderName,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        MarkdownMessageBody(document = row.contentTokens)
    }
}
