package dev.ipf.whitenoise.android.core.agent

/** Seconds a running subagent row may go without an edit before it reads "no news since". */
internal const val SUBAGENT_QUIET_SECONDS: ULong = 30uL * 60uL

/** True for a `task` item of kind `subagent`, the row a subagent thread hangs from. */
internal fun AgentItem.isSubagentTask(): Boolean = (body as? AgentItemBody.Task)?.kind == "subagent"

/** True for a subagent task that is still running or waiting for a person. */
internal fun AgentItem.isOpenSubagentTask(): Boolean = isSubagentTask() && state.isOpen

/**
 * The epoch second of the last edit of a `running` subagent task that has had none for 30 minutes at [nowSeconds], or
 * null. A waiting task is not quiet: it waits for a person. An item without a known time is never quiet.
 */
internal fun AgentItem.quietSince(nowSeconds: ULong): ULong? =
    updatedAt.takeIf {
        isSubagentTask() &&
            state == AgentItemState.Running &&
            it > 0uL &&
            nowSeconds >= it + SUBAGENT_QUIET_SECONDS
    }

/** What the running bar says about the subagents of a chat. */
internal data class SubagentBarState(
    val running: Int,
    val needsYou: Int,
    /** The task whose thread the bar opens: the first with a waiting request, else the first running. */
    val openTaskId: String,
    /** The description of the only running subagent, when there is one. */
    val singleDescription: String?,
    /** Last edit time of the quietest running subagent that has gone quiet. */
    val quietSince: ULong?,
)

/**
 * Summarises the open subagent [tasks] and the threads ([waitingTaskIds]) that hold requests the viewer can answer, or
 * null when no subagent is open. Tasks are in timeline order; a waiting request whose task is not loaded still counts.
 */
internal fun subagentBarState(
    tasks: List<AgentItem>,
    waitingTaskIds: List<String>,
    nowSeconds: ULong,
): SubagentBarState? {
    val open = tasks.filter { it.isOpenSubagentTask() }
    val openTaskId = waitingTaskIds.firstOrNull() ?: open.firstOrNull()?.rowId ?: return null
    return SubagentBarState(
        running = open.size,
        needsYou = waitingTaskIds.size,
        openTaskId = openTaskId,
        singleDescription =
            open.singleOrNull()?.let { (it.body as? AgentItemBody.Task)?.description?.takeIf(String::isNotBlank) },
        quietSince = open.mapNotNull { it.quietSince(nowSeconds) }.minOrNull(),
    )
}
