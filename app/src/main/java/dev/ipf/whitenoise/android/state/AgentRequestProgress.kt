package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.THREAD_MESSAGE_KIND

/**
 * Local progress of the viewer's answer or control. Admission and agent confirmation are separate.
 */
internal enum class AgentRequestStatus {
    Idle,
    Sending,
    AwaitingAgent,
}

/** Tracks requests across the inline rows, background activity and native row updates. */
@Stable
internal class AgentRequestProgress {
    private data class Pending(
        val agent: String,
        val admission: AgentRequestAdmission? = null,
    )

    private val pending = mutableStateMapOf<String, Pending>()

    var historyRevision by mutableLongStateOf(0L)
        private set

    val hasAdmittedRequests: Boolean get() = pending.values.any { it.admission != null }
    val admittedEventIds: Set<String> get() = pending.values.mapNotNull { it.admission?.eventId }.toSet()

    /**
     * Reports whether the row's request is idle, still being sent, or admitted and waiting for the agent to settle it.
     */
    fun status(rowId: String): AgentRequestStatus {
        val request = pending[rowId]
        return when {
            request?.admission != null -> AgentRequestStatus.AwaitingAgent
            request != null -> AgentRequestStatus.Sending
            else -> AgentRequestStatus.Idle
        }
    }

    /** Marks the row as sending to `agent`, replacing any earlier request for that row. */
    fun begin(
        rowId: String,
        agent: String,
    ) {
        pending[rowId] = Pending(agent)
    }

    /**
     * Records the admitted event for a sending row, or forgets the request when `admission` is null, and ignores rows
     * that are no longer pending.
     */
    fun completeAdmission(
        rowId: String,
        admission: AgentRequestAdmission?,
    ) {
        val request = pending[rowId] ?: return
        if (admission == null) pending.remove(rowId) else pending[rowId] = request.copy(admission = admission)
    }

    /** Forgets every request and bumps [historyRevision] so history reads started before the clear are discarded. */
    fun clear() {
        pending.clear()
        historyRevision += 1L
    }

    /**
     * Applies a native history read — dropping confirmed and invalidated admissions, restoring outstanding ones for
     * untracked targets — unless the state changed since `readRevision`, and returns true when an admission was
     * rejected.
     */
    fun reconcileHistory(
        history: AgentNativeRequestHistory,
        targets: List<AgentRequestTarget>,
        readRevision: Long,
    ): Boolean {
        if (readRevision != historyRevision) return false
        removeAdmissions { agent, id -> (agent to id) in history.confirmations }
        val rejected = reject(history.invalidatedIds)
        targets.forEach { target ->
            if (target.rowId !in pending) {
                history.outstanding(target)?.let { admission ->
                    pending[target.rowId] = Pending(target.agent, admission)
                }
            }
        }
        return rejected
    }

    /** Confirms admissions settled by the given rows, skipping the scan when nothing is awaiting an agent. */
    fun reconcile(rows: Sequence<TimelineMessageRecordFfi>) {
        if (!hasAdmittedRequests) return
        rows.forEach { row -> confirm(row.sender, row.agentSettlements()) }
    }

    /** Clears admissions to `sender` whose event ids appear in `eventIds`. */
    fun confirm(
        sender: String,
        eventIds: Sequence<String>,
    ) {
        val confirmed = eventIds.toSet()
        if (confirmed.isEmpty()) return
        removeAdmissions { agent, id -> agent == sender && id in confirmed }
    }

    /** Clears admissions whose event id is in `ids` and returns true when any were removed. */
    fun reject(ids: Set<String>): Boolean = ids.isNotEmpty() && removeAdmissions { _, id -> id in ids }

    /** Removes admitted requests that `matches` accepts and bumps [historyRevision] only when something was removed. */
    private fun removeAdmissions(matches: (agent: String, eventId: String) -> Boolean): Boolean {
        val completed =
            pending.entries.mapNotNull { (rowId, request) ->
                rowId.takeIf { request.admission?.eventId?.let { matches(request.agent, it) } == true }
            }
        if (completed.isEmpty()) return false
        completed.forEach(pending::remove)
        historyRevision += 1L
        return true
    }
}

/**
 * Event ids this row settles — from settlement tags on chat and thread messages, otherwise from the agent item — or
 * none for deleted or invalidated rows.
 */
private fun TimelineMessageRecordFfi.agentSettlements(): Sequence<String> {
    if (deleted || invalidationStatus != null) return emptySequence()
    return when (kind) {
        MARMOT_CHAT_EVENT_KIND, THREAD_MESSAGE_KIND -> tags.agentSettlementIds()
        else -> agentItem?.settles.orEmpty().asSequence()
    }
}

/**
 * Returns the progress retained for this account and group, so pending requests survive leaving and reopening the
 * conversation.
 */
internal fun ConversationController.retainedAgentRequestProgress(): AgentRequestProgress =
    appState.retainedConversationStates.agentRequestProgress(conversationAccountRef, group.groupIdHex)
