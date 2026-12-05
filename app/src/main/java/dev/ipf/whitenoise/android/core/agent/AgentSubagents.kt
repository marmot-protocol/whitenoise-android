package dev.ipf.whitenoise.android.core.agent

/** True for a `task` item of kind `subagent`, the row a subagent thread hangs from. */
internal fun AgentItem.isSubagentTask(): Boolean = (body as? AgentItemBody.Task)?.kind == "subagent"

/** True for a subagent task that is still running or waiting for a person. */
internal fun AgentItem.isOpenSubagentTask(): Boolean = isSubagentTask() && state.isOpen

/** What the running bar says about the subagents of a chat. */
internal data class SubagentBarState(
    val running: Int,
    val needsYou: Int,
    /** The task whose thread the bar opens: the first with a waiting request, else the first running. */
    val openTaskId: String,
    /** The description of the only running subagent, when there is one. */
    val singleDescription: String?,
)

/**
 * Summarises the open subagent [tasks] and the threads ([waitingTaskIds]) that hold requests the viewer can answer, or
 * null when no subagent is open. Tasks are in timeline order; a waiting request whose task is not loaded still counts.
 */
internal fun subagentBarState(
    tasks: List<AgentItem>,
    waitingTaskIds: List<String>,
): SubagentBarState? {
    val open = tasks.filter { it.isOpenSubagentTask() }
    val waiting = waitingTaskIds.distinct()
    val running = (open.map { it.rowId } + waiting).distinct().size
    val openTaskId = waiting.firstOrNull() ?: open.firstOrNull()?.rowId ?: return null
    return SubagentBarState(
        running = running,
        needsYou = waiting.size,
        openTaskId = openTaskId,
        singleDescription =
            open
                .singleOrNull()
                ?.takeIf { running == 1 }
                ?.let { (it.body as? AgentItemBody.Task)?.description?.takeIf(String::isNotBlank) },
    )
}
