package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.newestAgentCopy
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isUsableAgentItem
import dev.ipf.whitenoise.android.state.isUsableAgentWork
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val AGENT_SESSION_STREAM_RETRY_MS = 5_000L

/** Uses the tapped turn as a fallback display when every current copy was withdrawn. */
internal fun AgentOverTurns.newestLineCopy(
    copies: List<AgentItem>,
    tapped: AgentItem,
): AgentItem = copies.filter(::accepts).maxWithOrNull(newestAgentCopy) ?: tapped

/** Whether the known order, withdrawal or latest read rules out this turn as running. */
internal fun AgentOverTurns.hasEndedLineTurn(
    item: AgentItem,
    latest: AgentSelectorRead?,
): Boolean = item in this || !accepts(item) || latest?.hasChecked(item) == true

/** Rows invalidated or deleted by the projection until an upsert or a later native read sees a usable copy. */
internal class AgentProjectionRemovals {
    private var firstReadAfterRemoval by mutableStateOf(emptyMap<String, Long>())

    val rows: Set<String> get() = firstReadAfterRemoval.keys

    /** Whether the projection still marks this row as removed. */
    operator fun contains(rowId: String): Boolean = rowId in firstReadAfterRemoval

    /** Records removals and upserts in the same projection update. */
    fun note(
        removed: Set<String>,
        usable: Set<String>,
        nextRead: Long,
    ) {
        firstReadAfterRemoval = (firstReadAfterRemoval + removed.associateWith { nextRead }) - usable
    }

    fun awaitingRead(began: Long): Set<String> = firstReadAfterRemoval.filterValues { it <= began }.keys

    /** Versions the selector found after removal, including rows it did not choose to display. */
    fun seenAfterRemoval(read: AgentSelectorRead): Map<String, Long> {
        val eligible = awaitingRead(read.began)
        if (eligible.isEmpty()) return emptyMap()
        val chosen = (read.turns + listOfNotNull(read.turn)).associate { it.rowId to it.version }
        val returned = read.returnedTurns.associate { it.messageIdHex to it.version }
        return (chosen + returned).filterKeys { it in eligible }
    }

    /** Returns the removed rows that a read begun after their removal now sees as usable. */
    fun restore(
        read: AgentSelectorRead,
        over: AgentOverTurns,
    ): Set<String> {
        val restored = seenAfterRemoval(read).filter { (id, version) -> over.accepts(id, version) }.keys
        if (restored.isEmpty()) return restored
        firstReadAfterRemoval = firstReadAfterRemoval - restored
        return restored
    }
}

/**
 * Asks for a read on [changes] when the stream opens and whenever the runtime reports a change that could alter an
 * agent's latest session or turn in this chat, since the bounded loaded window can omit a newer one and its deletion.
 * While the stream is open the chat keeps its agent row lookups, which hear of each change here. [opened] completes
 * once the first attempt to open the stream has ended.
 */
internal suspend fun observeAgentSessionChanges(
    controller: ConversationController,
    account: String,
    group: String,
    changes: Channel<Unit>,
    opened: CompletableDeferred<Unit>,
) = withContext(Dispatchers.IO) {
    val history = controller.appState.retainedConversationStates.agentHistory(account, group)
    while (true) {
        val stream =
            withContext(NonCancellable) {
                runCatchingCancellable { controller.runtimeEventStreamOpener() }.getOrNull()
            }
        if (stream != null) history.streamOpened()
        opened.complete(Unit)
        try {
            currentCoroutineContext().ensureActive()
            if (stream != null) {
                changes.trySend(Unit)
                runCatchingCancellable {
                    while (true) {
                        val event = stream.next() ?: break
                        if (event.affectsAgentSessions(account, group)) {
                            history.changed(event)
                            controller.noteAgentProjectionChanges(event as MarmotEventFfi.ProjectionUpdated)
                            changes.trySend(Unit)
                        }
                    }
                }
            }
        } finally {
            if (stream != null) {
                history.streamClosed()
                withContext(NonCancellable) { runCatching { stream.destroy() } }
            }
        }
        delay(AGENT_SESSION_STREAM_RETRY_MS)
    }
}

/** Applies explicit removals and tombstones even for rows outside both loaded windows. */
private suspend fun ConversationController.noteAgentProjectionChanges(event: MarmotEventFfi.ProjectionUpdated) {
    val update = event.update.update
    val upserts = update.changes.filterIsInstance<TimelineMessageChangeFfi.Upsert>()
    val rows = (update.messages + upserts.map { it.message }).filter(TimelineMessageRecordFfi::mayChangeAgentSession)
    val sessions =
        rows.filter { it.isUsableAgentWork() }.associate { row ->
            val tag = checkNotNull(row.agentItem)
            row.messageIdHex to AgentSessionTag(tag.session?.takeIf(String::isNotBlank), tag.version.toLong())
        }
    val usable = sessions.keys
    val tombstones = rows.filter { it.deleted || it.invalidationStatus != null }.map { it.messageIdHex }
    val invalidated =
        update.changes
            .filterIsInstance<TimelineMessageChangeFfi.Remove>()
            .filter { it.reason == TimelineRemoveReasonFfi.INVALIDATED }
    val unusable = (tombstones + invalidated.map { it.messageIdHex }).toSet() - usable
    if (usable.isNotEmpty() || unusable.isNotEmpty()) {
        withContext(Dispatchers.Main.immediate) {
            val reads = agentTimeline.sessionReads
            reads.projectionRemovals.note(unusable, usable, reads.nextSerial)
            // A fresh history might have used a still-withdrawn row before the read reaches the UI.
            val alreadyRemoved = unusable.intersect(reads.absentRows)
            reads.reopen(reads.over.observeSessions(sessions, fromProjection = true) + reads.over.drop(alreadyRemoved))
            reads.learn(retaggedTurns(rows), left = unusable, present = usable)
        }
    }
}

/** Updates known turns that were retagged outside the transcript before a later read can reuse their old session. */
private fun ConversationController.retaggedTurns(rows: List<TimelineMessageRecordFfi>): List<AgentItem> =
    rows.filter { it.isUsableAgentItem(AGENT_TURN_ITEM) }.mapNotNull { row ->
        val tag = checkNotNull(row.agentItem)
        val session = tag.session?.takeIf(String::isNotBlank)
        val known = agentTimeline.sessionReads.turnsToCheck(row.sender, emptyList())
        val before = known.firstOrNull { it.rowId == row.messageIdHex }
        before
            ?.takeIf { tag.version.toLong() > it.version && session != it.namedSession }
            ?.let { agentTimeline.itemFor(row) }
    }

/**
 * True when the event is a projection update for this account and group that adds, removes or upserts a row which could
 * be a session or turn item, so callers should re-read sessions and turns.
 */
internal fun MarmotEventFfi.affectsAgentSessions(
    account: String,
    group: String,
): Boolean {
    val projection =
        (this as? MarmotEventFfi.ProjectionUpdated)
            ?.update
            ?.takeIf { it.accountLabel == account && it.update.groupIdHex == group }
            ?: return false
    val update = projection.update
    return update.messages.any(TimelineMessageRecordFfi::mayChangeAgentSession) ||
        update.changes.any { change ->
            when (change) {
                is TimelineMessageChangeFfi.Remove -> true
                is TimelineMessageChangeFfi.Upsert -> change.message.mayChangeAgentSession()
            }
        }
}

/**
 * True for agent item rows whose type is `session`, `turn` or not yet decoded, the only rows that can change an agent's
 * latest session or turn.
 */
private fun TimelineMessageRecordFfi.mayChangeAgentSession(): Boolean {
    val type = agentItem?.itemType
    return kind == AgentItemReader.ITEM_KIND && (type == null || type == "session" || type == "turn")
}
