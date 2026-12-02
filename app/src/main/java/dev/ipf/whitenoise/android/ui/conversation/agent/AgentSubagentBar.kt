@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.SubagentBarState
import dev.ipf.whitenoise.android.core.agent.isSubagentTask
import dev.ipf.whitenoise.android.core.agent.subagentBarState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.isUsableAgentItem
import kotlinx.coroutines.delay
import java.util.Date

/** How often a running row is re-checked against the 30 minute quiet rule. */
private const val QUIET_RECHECK_MILLIS = 60_000L

/** The subagent half of the running bar: its summary and which waiting requests it took over from the Review row. */
@Immutable
internal data class SubagentBar(
    val state: SubagentBarState?,
    /** Row ids of waiting requests that sit in a subagent thread; the bar opens their thread instead. */
    val waitingRowIds: Set<String>,
) {
    companion object {
        val None = SubagentBar(null, emptySet())
    }
}

/**
 * Reads the open subagent tasks from the loaded timeline (a bounded window, nested subagents included) and splits the
 * answerable [waiting] requests into those that live in a subagent thread and the rest. Re-reads once a minute so a row
 * that goes quiet is noticed without a new event.
 */
@Composable
internal fun rememberSubagentBar(
    controller: ConversationController,
    waiting: List<AgentItem>,
): SubagentBar {
    val timeline = controller.timeline
    val tasks = remember(timeline) { timeline.subagentTasks() }
    val waitingTasks = remember(timeline, waiting) { timeline.subagentWaiting(waiting) }
    val nowSeconds by produceState(System.currentTimeMillis() / 1000, tasks) {
        while (true) {
            value = System.currentTimeMillis() / 1000
            delay(QUIET_RECHECK_MILLIS)
        }
    }
    return remember(tasks, waitingTasks, nowSeconds) {
        SubagentBar(
            subagentBarState(tasks, waitingTasks.map { it.second }, nowSeconds.toULong()),
            waitingTasks.mapTo(HashSet()) { it.first },
        )
    }
}

private fun List<TimelineMessage>.subagentTasks(): List<AgentItem> =
    mapNotNull { row ->
        row.projected
            ?.takeIf { it.isUsableAgentItem("task") }
            ?.let { AgentItemReader.read(row.record, it) }
            ?.takeIf { it.isSubagentTask() }
    }

/** Pairs each waiting request that sits in a subagent thread with its task id, in the order of [waiting]. */
private fun List<TimelineMessage>.subagentWaiting(waiting: List<AgentItem>): List<Pair<String, String>> {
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

/** "no news since 14:02" in the viewer's time format. */
@Composable
internal fun subagentQuietText(sinceSeconds: ULong): String {
    val context = LocalContext.current
    val time = DateFormat.getTimeFormat(context).format(Date(sinceSeconds.toLong() * 1000))
    return stringResource(R.string.agent_subagents_quiet, time)
}
