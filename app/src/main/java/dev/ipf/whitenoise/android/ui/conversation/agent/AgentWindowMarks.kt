package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * The mark each of [agents] not yet in [seenMarks] gets from its latest session row in the chat's loaded rows, for the
 * agent button's frames before the session read lands. Only a window that reaches the chat's newest row counts: there
 * the newest usable session row is the one the read returns, while an older window could name a session the agent has
 * since replaced. Recomputed only when the rows, deletions or unseen agents change, so a recomposition does not rescan.
 * A loading button that shows one of these marks records it in [seenMarks] once the composition applies, so it keeps
 * that mark if the window moves before the read lands.
 */
@Composable
internal fun rememberWindowAgentMarks(
    controller: ConversationController,
    agents: List<AgentSelectorSlot>,
    seenMarks: MutableMap<String, SeenAgentMark>,
): Map<String, SeenAgentMark> {
    val timeline = controller.agentTimeline.rows
    val deleted = controller.deletedMessageIds
    val reachesNewest = !controller.hasMoreAfter
    val unseen = agents.map { it.pubkeyHex } - seenMarks.keys
    val marks =
        remember(timeline, deleted, reachesNewest, unseen) {
            if (reachesNewest) windowAgentMarks(timeline, deleted, unseen) else emptyMap()
        }
    SideEffect {
        agents.forEach { slot ->
            val mark = marks[slot.pubkeyHex]
            if (slot.loading && slot.agent == null && mark != null) seenMarks.putIfAbsent(slot.pubkeyHex, mark)
        }
    }
    return marks
}

/**
 * The mark of each of [agents]' newest usable session row in [timeline], keyed as [agents] spell them. An agent with no
 * such row, or whose newest one names no session, has no entry. MDK keeps a session's latest version on the row where
 * the session started, so that row can sit outside the window; then the agent has no entry either. One pass from the
 * newest row reads only session rows and stops once every agent is found.
 */
internal fun windowAgentMarks(
    timeline: List<AgentTimelineRow>,
    deletedMessageIds: Set<String>,
    agents: Collection<String>,
): Map<String, SeenAgentMark> {
    if (agents.isEmpty()) return emptyMap()
    val wanted = agents.associateByTo(HashMap()) { it.lowercase() }
    val marks = HashMap<String, SeenAgentMark>()
    for (row in timeline.asReversed()) {
        if (wanted.isEmpty()) break
        val agent =
            row.source
                .takeIf { it.isUsableItem("session") && it.messageId !in deletedMessageIds }
                ?.let { wanted.remove(it.sender.lowercase()) }
        if (agent != null) row.item?.let(::sessionMark)?.let { marks[agent] = it }
    }
    return marks
}

/** The mark of the session [item] starts, or null when it names no session. */
private fun sessionMark(item: AgentItem): SeenAgentMark? {
    val body = item.body as? AgentItemBody.Session
    val session = item.session?.takeIf { it.isNotBlank() }
    val lab = body?.let { agentLabFor(item.harness, it.settings) }
    return if (body == null || session == null) null else SeenAgentMark(session, lab)
}
