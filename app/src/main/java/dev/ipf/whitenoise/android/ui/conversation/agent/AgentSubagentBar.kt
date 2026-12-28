@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.SubagentBarState
import dev.ipf.whitenoise.android.core.agent.isSubagentTask
import dev.ipf.whitenoise.android.core.agent.subagentBarState
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage

/** The subagent half of the running bar: its summary and which waiting requests it took over from the Review row. */
@Immutable
internal data class AgentSubagentBar(
    val state: SubagentBarState?,
    /** Row ids of waiting requests that sit in a subagent thread; the bar opens their thread instead. */
    val waitingRowIds: Set<String>,
) {
    companion object {
        val None = AgentSubagentBar(null, emptySet())
    }
}

/**
 * Reads the open subagent tasks from the loaded timeline (a bounded window, nested subagents included) and splits the
 * answerable [waiting] requests into those that live in a subagent thread and the rest.
 */
@Composable
internal fun rememberSubagentBar(
    controller: ConversationController,
    waiting: List<AgentItem>,
): AgentSubagentBar {
    val account = controller.conversationAccountRef
    val blocks = controller.appState.runtimeMirrors.blocks
    val agentRows = controller.agentTimeline.rows
    val rawTasks = remember(agentRows) { agentRows.subagentTasks() }
    val tasks = rawTasks.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val allowedWaiting = waiting.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val waitingTasks =
        if (allowedWaiting.isEmpty()) {
            emptyList()
        } else {
            val timeline = controller.timeline
            remember(timeline, allowedWaiting) { timeline.subagentWaiting(allowedWaiting) }
        }
    return remember(tasks, waitingTasks) {
        AgentSubagentBar(
            subagentBarState(tasks, waitingTasks.map { it.second }),
            waitingTasks.mapTo(HashSet()) { it.first },
        )
    }
}

/** Selects usable task rows before decoding them for the subagent bar. */
private fun List<AgentTimelineRow>.subagentTasks(): List<AgentItem> =
    mapNotNull { row ->
        if (row.source.isUsableItem("task")) row.item?.takeIf { it.isSubagentTask() } else null
    }

/** Pairs each waiting request that sits in a subagent thread with its task id, in the order of [waiting]. */
private fun List<TimelineMessage>.subagentWaiting(waiting: List<AgentItem>): List<Pair<String, String>> {
    if (waiting.isEmpty()) return emptyList()
    val rows = associateBy { it.record.messageIdHex }
    return waiting.mapNotNull { item ->
        val projected = rows[item.rowId]?.projected
        agentThreadDestination(projected) { this }?.let { item.rowId to it }
    }
}

/** "2 subagents running · 1 needs you", or only the first half when nothing waits. */
@Composable
internal fun subagentBarTitle(state: SubagentBarState): String {
    val running = pluralStringResource(R.plurals.agent_subagents_running, state.running, state.running)
    if (state.needsYou == 0) return running
    val needs = pluralStringResource(R.plurals.agent_subagents_need_you, state.needsYou, state.needsYou)
    return stringResource(R.string.agent_subagents_bar_joined, running, needs)
}
