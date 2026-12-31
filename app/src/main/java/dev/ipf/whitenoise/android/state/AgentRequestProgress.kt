package dev.ipf.whitenoise.android.state

import android.os.SystemClock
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
@Suppress("TooManyFunctions") // One tracked request lifecycle for generic actions and model selections.
internal class AgentRequestProgress(
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Pending(
        val agent: String,
        val admission: AgentRequestAdmission? = null,
        val deadline: Long? = null,
        val noResponse: Boolean = false,
        val retryOf: AgentRequestAdmission? = null,
        // Sent while the settlement stream covered it, so its reply arrives live or on the newest page.
        val recent: Boolean = false,
    ) {
        // A pending retry hides the note but still accepts a receipt for the previous attempt.
        val expired: AgentRequestAdmission? get() = if (noResponse) admission else retryOf
        val trackedId: String? get() = (admission ?: retryOf)?.eventId
    }

    private var mountedObservers = 0
    private var settlementObservers = 0
    private var streamFailed = false

    private val recentModelTokens = mutableStateMapOf<String, String>()
    private val confirmedModelAdmissions = mutableStateMapOf<String, String>()

    /** A controller can send without a chat on screen. Only a mounted observer will open a stream. */
    fun mountSettlementObserver(): () -> Unit {
        mountedObservers++
        return {
            mountedObservers--
            if (mountedObservers == 0) recoverMissedReceipts()
        }
    }

    /** Recover on EOF or failure. Normal cancellation after a reply can overlap the next agent's admission. */
    suspend fun watchSettlementStream(subscribe: suspend () -> Unit) {
        streamFailed = false
        runCatchingCancellable { subscribe() }
        if (settlementObservers == 0) {
            streamFailed = true
            recoverMissedReceipts()
        }
    }

    /** Only count a subscription after the native stream has returned its initial snapshot. */
    suspend fun observeLiveSettlements(observe: suspend () -> Unit) {
        settlementObservers++
        try {
            observe()
        } finally {
            settlementObservers--
        }
    }

    /** A stream gap or chat exit makes older receipts eligible for recovery, including during admission. */
    private fun recoverMissedReceipts() {
        recentModelTokens.clear()
        pending.toMap().forEach { (rowId, request) ->
            if (request.recent) pending[rowId] = request.copy(recent = false)
        }
    }

    /** A full snapshot can omit an older settlement even while it still contains the request. */
    fun recoverUnsettledSnapshotRequests(
        opening: Set<String>,
        visible: Set<String>,
    ) {
        val models = modelChanges.values.filter { it.eventId in opening && it.status == AgentModelChangeStatus.Pending }
        val modelIds = models.mapNotNullTo(mutableSetOf()) { it.eventId }
        val missingModels = models.filter { it.eventId !in visible }
        pending.toMap().forEach { (rowId, request) ->
            val missing = request.trackedId in opening && request.trackedId !in visible
            if (request.recent && missing) pending[rowId] = request.copy(recent = false)
        }
        val unsettledOtherRequest =
            pending.values.any { !it.recent && it.trackedId in opening && it.trackedId !in modelIds }
        // A request sent while the stream listened has its receipt on this page or live, like a recent model. Any
        // other generic receipt can predate a visible request.
        if (unsettledOtherRequest || missingModels.any { !isRecentModel(it) }) recoveryRevision += 1L
        missingModels.forEach { recentModelTokens.remove(it.target.agent.lowercase()) }
    }

    /** Freeze the scope before leaving the UI dispatcher for a native read. */
    fun requestReplay(): AgentRequestReplay {
        val models =
            modelChanges.values
                .filter { it.status == AgentModelChangeStatus.Pending }
                .mapNotNull { change -> change.eventId?.let { it to change } }
                .toMap()
        // A pending model choice keeps its own recency. Any other request sent while the stream listened, such as an
        // unanswered Stop, needs only the newest page, so it cannot hold up a model receipt behind a deep read.
        val recentRequests =
            pending.values
                .filter { it.recent }
                .mapNotNull { it.admission?.eventId }
                .filterNot(models::containsKey)
        return AgentRequestReplay(
            admittedIds = admittedEventIds,
            models = models,
            recentOnly = models.filterValues(::isRecentModel).keys + recentRequests,
            finishedIds = confirmedModelAdmissions.values.toSet() + retiredModelAdmissions.values,
        )
    }

    /** Mounted prompts can wait for their own opening stream. Detached sends need a usable snapshot. */
    fun awaitingMountedModel(change: AgentModelChange): Boolean = mountedObservers > 0 && isRecentModel(change)

    private fun isRecentModel(change: AgentModelChange): Boolean =
        change.status == AgentModelChangeStatus.Pending &&
            change.token == recentModelTokens[change.target.agent.lowercase()]

    /** Send can leave the draft in place immediately while the chat owns confirmation. */
    fun awaitingLiveModel(change: AgentModelChange): Boolean {
        if (settlementObservers == 0) return false
        return change.status == AgentModelChangeStatus.Pending
    }

    private val pending = mutableStateMapOf<String, Pending>()

    // A clock rollback can leave a replaced request ahead of its retry in native history.
    private val replaced = mutableMapOf<String, Set<String>>()
    private val modelChanges = mutableStateMapOf<String, AgentModelChange>()

    // Retry may replace a timed-out model control, but must never reuse it or revive its old row.
    private val retiredModelAdmissions = mutableStateMapOf<String, String>()

    val trackedModelAgents: Set<String> get() = modelChanges.keys.toSet()

    private val unaddressedAnswerAgents = mutableStateMapOf<String, Boolean>()

    /** Whether the selection or a subsequent session observation says the agent may answer plain group text. */
    fun answersUnaddressed(agent: String): Boolean = unaddressedAnswerAgents[agent.lowercase()] == true

    /** Returns the current model choice for this agent regardless of pubkey case. */
    fun modelChange(agent: String): AgentModelChange? = modelChanges[agent.lowercase()]

    /** Returns the obsolete event that must be skipped when admitting a retry to this row. */
    fun retiredModelAdmission(rowId: String): String? = retiredModelAdmissions[rowId]

    /** Starts tracking a person's model choice for an agent, replacing any earlier one. */
    fun beginModelChange(
        change: AgentModelChange,
        answersUnaddressed: Boolean = false,
    ) {
        val agent = change.target.agent.lowercase()
        if (streamCoversNextAdmission) recentModelTokens[agent] = change.token
        unaddressedAnswerAgents[agent] = answersUnaddressed
        modelChanges[agent] = change
    }

    /** Updates only the exact attempt that owns the callback. */
    fun admitModelChange(
        target: AgentRequestTarget,
        token: String,
        admission: AgentRequestAdmission?,
    ) {
        val change = modelChange(target.agent)?.takeIf { it.token == token } ?: return
        if (admission == null) {
            failModelChange(change)
        } else if (change.status == AgentModelChangeStatus.Unconfirmed) {
            retireModelAdmission(target.rowId, admission.eventId)
        } else {
            modelChanges[target.agent.lowercase()] = change.copy(eventId = admission.eventId)
        }
    }

    /** Confirms or fails pending choices from receipts that name their request. */
    fun observeModelSettlements(settlements: Sequence<AgentModelSettlement>) {
        settlements.forEach { settlement ->
            val change =
                modelChange(settlement.sender)?.takeIf {
                    it.eventId == settlement.requestId && it.status == AgentModelChangeStatus.Pending
                } ?: return@forEach
            when {
                settlement.refused -> failModelChange(change)
                settlement.matches(change) -> {
                    confirmedModelAdmissions[change.target.rowId] = settlement.requestId
                    modelChanges[change.target.agent.lowercase()] =
                        change.copy(
                            status = AgentModelChangeStatus.Confirmed,
                            confirmedVersion = settlement.version,
                        )
                }
            }
        }
    }

    /** Fails a choice whose session timed out, closed or reports a different model; otherwise keeps it. */
    fun observeModelSession(
        change: AgentModelChange,
        current: AgentModelSession?,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        val agent = change.target.agent.lowercase()
        if (modelChanges[agent] != change) return
        if (current != null) unaddressedAnswerAgents[agent] = current.answersUnaddressed
        val sessionChanged =
            current == null || current.session != change.session || current.rowId != change.target.rowId
        val newEnough = current != null && change.confirmedVersion?.let { current.version >= it } != false
        val reported = current?.model
        val modelChanged =
            change.status == AgentModelChangeStatus.Confirmed && newEnough && !agentModelMatches(change.value, reported)
        if (change.timedOut(now) || sessionChanged || modelChanged) {
            failModelChange(change)
        } else if (change.followUpTurnRowId != null && current?.activeTurnRowId != change.followUpTurnRowId) {
            setModelFollowUp(change, null)
        }
    }

    /** Expires this choice only if it is still pending and still owns the model hold. */
    fun expireModelChange(
        change: AgentModelChange,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        if (change.timedOut(now)) failModelChange(change)
    }

    /** Accepts the model the agent currently reports in place of an unconfirmed choice. */
    fun useCurrentModel(
        change: AgentModelChange,
        session: AgentModelSession,
    ) {
        if (modelChange(change.target.agent) != change || change.status != AgentModelChangeStatus.Unconfirmed) return
        val model = session.model ?: return
        val replacement =
            change.copy(
                target = change.target.copy(rowId = session.rowId),
                session = session.session,
                value = model,
                status = AgentModelChangeStatus.Confirmed,
                confirmedVersion = session.version,
                followUpTurnRowId = null,
                displayValue = change.namesBeside(session).second ?: model,
            )
        modelChanges[change.target.agent.lowercase()] = replacement
        modelAnswers += 1
    }

    /** Drops an unconfirmed choice at the person's request. Counted like Use, so a Send waiting for recipients ends. */
    fun dismissModelChange(change: AgentModelChange) {
        if (modelChange(change.target.agent) != change) return
        finishModelPrompt(change)
        modelAnswers += 1
    }

    /** Arms or clears a separate choice to follow up in the named running turn. */
    fun setModelFollowUp(
        change: AgentModelChange,
        turnRowId: String?,
    ) {
        val agent = change.target.agent.lowercase()
        if (modelChanges[agent] == change) modelChanges[agent] = change.copy(followUpTurnRowId = turnRowId)
    }

    /** Forgets a choice a prompt consumed or a person dismissed, if it is still the current one. */
    fun finishModelPrompt(change: AgentModelChange) {
        val agent = change.target.agent.lowercase()
        if (modelChanges[agent] == change) {
            modelChanges.remove(agent)
            unaddressedAnswerAgents.remove(agent)
        }
    }

    /** Marks a choice unconfirmed so Send waits for an explicit recovery. */
    private fun failModelChange(change: AgentModelChange) {
        val agent = change.target.agent.lowercase()
        if (modelChanges[agent] != change || change.status == AgentModelChangeStatus.Unconfirmed) return
        change.eventId?.let { retireModelAdmission(change.target.rowId, it) }
        modelChanges[agent] = change.copy(status = AgentModelChangeStatus.Unconfirmed)
        historyRevision += 1L
    }

    /** Excludes an obsolete event from history restoration and releases its generic request guard. */
    private fun retireModelAdmission(
        rowId: String,
        id: String,
    ) {
        retiredModelAdmissions[rowId] = id
        removeAdmissions { _, eventId -> eventId == id }
    }

    /** Counts the choices answered with Use or Dismiss, so a Send waiting for its recipients ends on an answer. */
    var modelAnswers by mutableLongStateOf(0L)
        private set

    /** A reconnect can request another read without invalidating the one already in progress. */
    var recoveryRevision by mutableLongStateOf(0L)
        private set

    var historyRevision by mutableLongStateOf(0L)
        private set

    val hasPendingModelReceipt: Boolean
        get() = modelChanges.values.any { it.status == AgentModelChangeStatus.Pending && it.eventId != null }

    /** Poll for invalidations only while the user is waiting. Late receipts still arrive via the stream. */
    val hasPendingDeliveries: Boolean
        get() = pending.values.any { it.admission != null && !it.noResponse } || hasPendingModelReceipt

    /** Keep listening for authenticated settlements after the timer has released the controls. */
    val hasAdmittedRequests: Boolean
        get() = hasPendingDeliveries || pending.values.any { it.expired != null }
    val admittedEventIds: Set<String>
        get() =
            (
                pending.values.mapNotNull { it.trackedId } +
                    modelChanges.values
                        .filter { it.status == AgentModelChangeStatus.Pending }
                        .mapNotNull { it.eventId }
            ).toSet()

    /**
     * Reports whether the row's request is idle, still being sent, or admitted and waiting for the agent to settle it.
     */
    fun status(rowId: String): AgentRequestStatus {
        val request = pending[rowId]
        return when {
            request?.noResponse == true -> AgentRequestStatus.Idle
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
        val previous = pending[rowId]?.takeIf { it.agent == agent }
        pending[rowId] = Pending(agent, retryOf = previous?.expired, recent = streamCoversNextAdmission)
    }

    /** The next admission starts a subscription when the last one has settled, or joins the one still listening. */
    private val streamCoversNextAdmission: Boolean get() = !hasAdmittedRequests || !streamFailed

    /** A failed retry restores the previous unanswered event unless a late receipt already cleared it. */
    fun completeAdmission(
        rowId: String,
        admission: AgentRequestAdmission?,
    ) {
        val request = pending[rowId] ?: return
        when {
            admission != null -> {
                request.retryOf?.let { replaced[rowId] = replaced[rowId].orEmpty() + it.eventId }
                pending[rowId] = admitted(rowId, request.agent, admission).copy(recent = request.recent)
            }
            request.retryOf != null -> {
                pending[rowId] = Pending(request.agent, request.retryOf, noResponse = true)
                // The observed id did not change. Recheck for a rejection while the retry was sending.
                historyRevision += 1L
            }
            else -> pending.remove(rowId)
        }
    }

    /** Keep the event for late replies even after the user can try again. */
    fun noResponse(rowId: String): Boolean = pending[rowId]?.noResponse == true

    /** Share one snapshot of obsolete event ids between native admission and history restoration. */
    fun excludedAdmissionIds(rowId: String): Set<String> =
        buildSet {
            addAll(replaced[rowId].orEmpty())
            retiredModelAdmission(rowId)?.let(::add)
            pending[rowId]?.expired?.eventId?.let(::add)
        }

    /** The model picker owns its own timeout and requires explicit recovery. */
    private fun admitted(
        rowId: String,
        agent: String,
        admission: AgentRequestAdmission,
    ): Pending {
        val model = modelChange(agent)
        if (model?.target?.rowId == rowId && model.status == AgentModelChangeStatus.Pending) {
            return Pending(agent, admission)
        }
        val remaining = admission.remainingMillis()
        return if (remaining == 0L) {
            Pending(agent, admission, noResponse = true)
        } else {
            Pending(agent, admission, deadline = elapsedMillis() + remaining)
        }
    }

    /** A single conversation timer follows the earliest admission, including restored rows. */
    val nextDeadline: Long? get() = pending.values.mapNotNull { it.deadline }.minOrNull()

    /** Time spent outside this chat still counts towards the original deadline. */
    fun waitMillis(deadline: Long): Long = (deadline - elapsedMillis()).coerceAtLeast(0L)

    /** Release only the attempts still waiting at their own deadline. Keep confirmations observable. */
    fun expireRequests() {
        val now = elapsedMillis()
        pending.toMap().forEach { (rowId, request) ->
            if (request.deadline != null && request.deadline <= now) {
                pending[rowId] = request.copy(deadline = null, noResponse = true)
            }
        }
    }

    /** Forgets every request and bumps [historyRevision] so history reads started before the clear are discarded. */
    fun clear() {
        pending.clear()
        replaced.clear()
        modelChanges.clear()
        unaddressedAnswerAgents.clear()
        retiredModelAdmissions.clear()
        confirmedModelAdmissions.clear()
        recentModelTokens.clear()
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
        observeModelSettlements(history.modelSettlements.asSequence())
        removeAdmissions { agent, id -> (agent to id) in history.confirmations }
        val rejected = reject(history.invalidatedIds)
        targets.forEach { target ->
            if (target.rowId !in pending) {
                history
                    .outstanding(target)
                    ?.takeUnless { it.eventId in excludedAdmissionIds(target.rowId) }
                    ?.takeUnless { it.eventId == confirmedModelAdmissions[target.rowId] }
                    ?.let { pending[target.rowId] = admitted(target.rowId, target.agent, it) }
            }
        }
        return rejected
    }

    /** Confirms admissions settled by the given rows, skipping the scan when nothing is awaiting an agent. */
    fun reconcile(rows: Sequence<TimelineMessageRecordFfi>) {
        if (!hasAdmittedRequests) return
        rows.forEach { row ->
            observeModelSettlements(row.projectedAgentModelSettlements())
            confirm(row.sender, row.agentSettlements())
        }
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
    fun reject(ids: Set<String>): Boolean {
        val rejected = modelChanges.values.filter { it.eventId in ids && it.status == AgentModelChangeStatus.Pending }
        rejected.forEach(::failModelChange)
        return removeAdmissions { _, id -> id in ids } || rejected.isNotEmpty()
    }

    /** Removes admitted requests that `matches` accepts and bumps [historyRevision] only when something was removed. */
    private fun removeAdmissions(matches: (agent: String, eventId: String) -> Boolean): Boolean {
        val completed =
            pending.filterValues { request ->
                request.trackedId?.let { matches(request.agent, it) } == true
            }
        if (completed.isEmpty()) return false
        completed.forEach { (rowId, request) ->
            if (request.retryOf == null) pending.remove(rowId) else pending[rowId] = request.copy(retryOf = null)
        }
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
