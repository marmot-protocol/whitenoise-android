@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.isAgentThreadRow
import dev.ipf.whitenoise.android.state.CONVERSATION_WINDOW_MAX_ROWS
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.ConversationWindowJumpResult
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.isUsableAgentSession
import dev.ipf.whitenoise.android.state.openTimelineWithFallback
import dev.ipf.whitenoise.android.state.retryConversationWindowJump
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.StateAction
import dev.ipf.whitenoise.android.ui.common.StateContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The sheet owns a live history window separate from the chat's viewport and paging. */
@Composable
internal fun AgentActivityHistory(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
    threadTaskId: String? = null,
) {
    val account = controller.conversationAccountRef ?: return
    var attempt by remember(controller) { mutableIntStateOf(0) }
    val history = remember(controller, attempt) { ActivityHistoryWindow() }
    val reveal = remember(history, threadTaskId) { OlderPageReveal() }
    val scope = rememberCoroutineScope()
    history.CollectWhileStarted { openLatestAgentActivity(appState, controller, account) }
    val agentSessions = rememberConversationAgentSessions(controller)
    LaunchedEffect(history, agentSessions) { history.followTurns(agentSessions) }

    val page = history.page
    val subagentTask = rememberSubagentThreadTask(controller, page, threadTaskId)
    ObserveAgentSettlements(controller, LocalAgentRequestProgress.current, history.settlementRows, subagentTask)
    val threadParents = rememberAgentThreadParents(controller, page, threadTaskId)
    val deleted = controller.deletedMessageIds
    val rows by remember(history, deleted, threadTaskId, threadParents) {
        derivedStateOf(structuralEqualityPolicy()) {
            history.page
                ?.let { activityHistoryRows(it, deleted, threadTaskId = threadTaskId, threadParents = threadParents) }
                .orEmpty()
        }
    }
    subagentTask?.let { AgentSubagentThreadHeader(it, appState, controller, readOnly) }
    if (rows.isNotEmpty()) {
        val sessions =
            if (threadTaskId == null) activeAgentSessions(history, agentSessions) else emptyMap()
        key(threadTaskId) {
            AgentActivityList(
                rows,
                appState,
                controller,
                readOnly,
                activeSessions = sessions,
                olderReveal = reveal,
            )
        }
    }
    if (threadTaskId != null) AgentSubagentThreadNote()
    AgentActivityHistoryState(
        disconnected = history.disconnected,
        loading = page == null,
        empty = rows.isEmpty(),
        onRetry = { attempt++ },
    )
    if (!history.disconnected && page != null) {
        ActivityPagingControls(page, history.paging) { older ->
            scope.launch { history.pageAndReveal(older, reveal, controller) }
        }
    }
}

/** Keeps this window collecting through [open] while the screen is started, from the first composition's [open]. */
@Composable
internal fun ActivityHistoryWindow.CollectWhileStarted(open: suspend () -> ConversationTimelineSubscriptionHandle) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(this, lifecycle) {
        collectWhileStarted(lifecycle, open)
    }
}

/**
 * Maps each agent that has a usable session row on the visible page to its latest session message id, from the chat's
 * agent reads, omitting agents not yet read.
 */
@Composable
private fun activeAgentSessions(
    history: ActivityHistoryWindow,
    sessions: ConversationAgentSessions,
): Map<String, String> {
    val visible =
        history.page
            ?.messages
            .orEmpty()
            .sessionRows()
    if (visible.isEmpty()) return emptyMap()
    val senders = remember(visible) { visible.map { it.first }.distinct() }
    sessions.See(senders)
    return senders.mapNotNull { sender -> sessions.read(sender)?.session?.let { sender to it.rowId } }.toMap()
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

/**
 * The sheet's non-list states through the shared state layout: a failure that says what went wrong with Retry,
 * a labelled spinner while the first page loads, and the empty note. Draws nothing once rows are showing.
 */
@Composable
internal fun AgentActivityHistoryState(
    disconnected: Boolean,
    loading: Boolean,
    empty: Boolean,
    onRetry: () -> Unit,
) {
    val stateModifier = Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.Section)
    when {
        disconnected ->
            StateContent(
                modifier = stateModifier,
                message = stringResource(R.string.agent_activity_load_failed),
                primary = StateAction(stringResource(R.string.retry), onClick = onRetry),
            )
        loading ->
            StateContent(
                modifier = stateModifier,
                progress = true,
                progressLabel = stringResource(R.string.agent_activity_loading),
            )
        empty -> AgentActivityEmpty()
    }
}

private const val AGENT_SESSION_STREAM_RETRY_MS = 5_000L

/** Lists each usable session row on the page as a (sender, message id) pair, in page order. */
private fun List<TimelineMessageRecordFfi>.sessionRows(): List<Pair<String, String>> =
    filter(TimelineMessageRecordFfi::isUsableAgentSession).map { it.sender to it.messageIdHex }

/** Opens a timeline subscription positioned at the latest rows of the conversation, on the Marmot I/O dispatcher. */
internal suspend fun openLatestAgentActivity(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
): ConversationTimelineSubscriptionHandle =
    appState.marmotIo {
        openTimelineWithFallback(
            account,
            controller.group.groupIdHex,
            CONVERSATION_WINDOW_MAX_ROWS,
            mode = ConversationOpenModeFfi.LATEST,
        )
    }

/**
 * Shows Older and Newer buttons only for directions the page can still extend, disabling both while a page request is
 * in flight.
 */
@Composable
private fun ActivityPagingControls(
    page: TimelinePageFfi,
    paging: Boolean,
    onPage: (older: Boolean) -> Unit,
) {
    if (!page.hasMoreBefore && !page.hasMoreAfter) return
    Row(Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.Related)) {
        if (page.hasMoreBefore) {
            TextButton(onClick = { onPage(true) }, enabled = !paging) {
                Text(stringResource(R.string.agent_activity_older))
            }
        }
        if (page.hasMoreAfter) {
            TextButton(onClick = { onPage(false) }, enabled = !paging) {
                Text(stringResource(R.string.agent_activity_newer))
            }
        }
    }
}

/** One opened activity window. [removals] can come from an earlier one that a retry replaces. */
internal class ActivityHistoryWindow(
    removals: MutableState<AgentTurnRemovals> = mutableStateOf(AgentTurnRemovals()),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private var subscription: ConversationTimelineSubscriptionHandle? = null

    /** Asks the open collection's follower to return the window to the latest; null while nothing is collecting. */
    private var followRequests: SendChannel<Unit>? = null
    var page by mutableStateOf<TimelinePageFfi?>(null)
        private set

    /** The turn rows that pages have shown to leave the chat, and those that will expire. */
    private var removals by removals

    /** Reads the current page with a fresh retention cutoff. */
    fun overviewInputs(): List<AgentItemReader.Input>? = page?.messages?.let { agentOverviewInputs(it, nowMillis()) }

    /** Rechecks retention on page or deletion changes and emits only when what the overview takes from them changes. */
    fun observeOverviewInputs(deleted: () -> Set<String>) =
        snapshotFlow {
            val inputs = overviewInputs()
            val usable = inputs.orEmpty().mapTo(HashSet()) { it.rowId }
            val turns = page?.messages.orEmpty().filter(TimelineMessageRecordFfi::isAgentTurn)
            val unusable = turns.map { it.messageIdHex }.filterNot { it in usable }
            AgentOverviewPage(inputs, deleted(), removals.gone(unusable, nowMillis()), removals.deadlines)
        }

    /** Request confirmation also needs the ordinary rows that carry settlement tags. */
    val settlementRows by derivedStateOf(structuralEqualityPolicy()) {
        page?.messages.orEmpty().filter(TimelineMessageRecordFfi::isAgentSettlementRow)
    }

    var paging by mutableStateOf(false)
        private set
    var disconnected by mutableStateOf(false)
        private set

    /**
     * Collects through [collect] only while [lifecycle] is at least STARTED, so a hidden sheet holds no native stream.
     * Each return to STARTED opens exactly one new subscription and keeps the last page on screen until it replaces it.
     * After the stream fails or ends, the window stays disconnected until the person retries with a new window.
     */
    suspend fun collectWhileStarted(
        lifecycle: Lifecycle,
        open: suspend () -> ConversationTimelineSubscriptionHandle,
    ) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!disconnected) collect(open)
        }
    }

    /**
     * Opens the subscription and lands each window it emits until the stream ends or the caller is cancelled, then
     * releases the handle. A cancelled collection, such as a lifecycle stop, keeps the last page for the next one,
     * which reopens on that page when it was an older one. A stream that fails or ends clears the page and marks the
     * window disconnected.
     */
    suspend fun collect(open: suspend () -> ConversationTimelineSubscriptionHandle) {
        runCatchingCancellable {
            // Keep ownership of the native handle if the sheet closes during open.
            val active = withContext(NonCancellable) { open() }
            subscription = active
            try {
                currentCoroutineContext().ensureActive()
                coroutineScope {
                    // Runs the returns to the latest that landings ask for, so the stream keeps draining meanwhile.
                    val requests = Channel<Unit>(Channel.CONFLATED)
                    followRequests = requests
                    val follower = launch { requests.consumeEach { if (!paging) followLatest(active) } }
                    val kept = page
                    val snapshot = active.snapshot()
                    if (kept == null || !recenter(active, kept)) snapshot?.let { landIdle(active, it) }
                    while (true) {
                        val replacement = active.nextWindow() ?: break
                        landIdle(active, replacement)
                    }
                    follower.cancel()
                }
            } finally {
                subscription = null
                followRequests = null
                release(active)
            }
        }
        page = null
        disconnected = true
    }

    /**
     * Recenters a reopened subscription on the middle row of [kept] when a stop left the sheet on an older page, so
     * the return does not jump to the newest rows. The jump retries MDK's not-ready and superseded answers the way
     * the chat's jumps do, while [kept] stays on screen. Returns false, so the caller shows the newest page, only for a
     * newest page, a missing row or an unsupported jump. Spent retries return true and keep [kept], since MDK keeps
     * the jump pending and later delivers the recentered page through `nextWindow()`. An Older or Newer page chosen
     * meanwhile ends the retries, and no recentered page is installed over it.
     */
    private suspend fun recenter(
        active: ConversationTimelineSubscriptionHandle,
        kept: TimelinePageFfi,
    ): Boolean {
        if (!kept.hasMoreAfter) return false
        val middle = kept.messages.getOrNull(kept.messages.size / 2)?.messageIdHex ?: return false
        val keptShown = { subscription === active && page === kept }
        var landed = false
        val result =
            retryConversationWindowJump(
                subscription = active,
                messageIdHex = middle,
                targetLoaded = { landed },
                jumpIfActive = { handle, id -> runCatchingCancellable { handle.jumpToMessage(id) }.getOrNull() },
                installPage = { recentered ->
                    if (keptShown()) {
                        landIdle(active, recentered)
                        landed = subscription === active && page?.messages?.any { it.messageIdHex == middle } == true
                    }
                },
                isCurrent = keptShown,
            )
        return result != ConversationWindowJumpResult.MISSING && result != ConversationWindowJumpResult.UNSUPPORTED
    }

    /** Cancels and closes the native handle even when the calling coroutine is already cancelled. */
    private suspend fun release(active: ConversationTimelineSubscriptionHandle) {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                active.cancel()
            } finally {
                active.close()
            }
        }
    }

    /**
     * Requests one half-window page in the given direction, returning false without paging when no subscription is open
     * and true while an earlier request is still running.
     */
    suspend fun move(older: Boolean): Boolean {
        val active = subscription ?: return false
        return paging || page(active, older)
    }

    /**
     * Paginates the active subscription, anchoring its oldest row first for an Older request, and lands the advanced
     * page. After a Newer request, a window that reached the newest rows, through this answer or through the stream
     * meanwhile, follows the latest again, so live rows keep joining it. Returns false when the request fails or does
     * not advance while its subscription is still current. A request interrupted by a stop returns true.
     */
    private suspend fun page(
        active: ConversationTimelineSubscriptionHandle,
        older: Boolean,
    ): Boolean {
        paging = true
        try {
            val result =
                runCatchingCancellable {
                    if (older) {
                        active.anchorOldestRowBeforeOlder()?.let { land(active, it) }
                        active.paginateBackwards(CONVERSATION_WINDOW_MAX_ROWS / 2u)
                    } else {
                        active.paginateForwards(CONVERSATION_WINDOW_MAX_ROWS / 2u)
                    }
                }.getOrNull()
            (result as? TimelinePageOutcome.Advanced)?.let { land(active, it.page) }
            if (!older) followLatest(active)
            // A stop or a new subscription interrupted the request, which is not a failed page.
            return result is TimelinePageOutcome.Advanced || subscription !== active
        } finally {
            paging = false
        }
    }

    /**
     * The one step every window lands through: a page, an anchor, a stream replacement, a recentered window or a return
     * to the latest. Shows [active]'s latest installed window, falling back to [replacement], and ignores windows from
     * a subscription that has since been replaced. Returns whether the shown window now needs to follow the latest.
     */
    private fun land(
        active: ConversationTimelineSubscriptionHandle,
        replacement: TimelinePageFfi,
    ): Boolean {
        if (subscription !== active) return false
        val landed = active.latestInstalledWindow()?.page ?: replacement
        removals = removals.next(page, landed)
        page = landed
        return active.needsToFollowLatest()
    }

    /**
     * Lands a window that arrived outside any Older or Newer request, from the stream or a recenter, and hands a
     * needed return to the latest to the follower. A request in flight decides for itself once it ends.
     */
    private fun landIdle(
        active: ConversationTimelineSubscriptionHandle,
        replacement: TimelinePageFfi,
    ) {
        if (land(active, replacement) && !paging) followRequests?.trySend(Unit)
    }

    /**
     * Returns a window that shows the newest rows without following the latest to the latest, and lands the answer
     * (#6156). It holds [paging] while it runs. As with the chat's return to the latest, a stale answer never replaces
     * a newer window: the command quotes the installed revision, so a live window installed meanwhile makes MDK answer
     * superseded, no Older or Newer page starts meanwhile, and [land] ignores an answer that ends after a stop or a new
     * subscription. A failed or unchanged answer leaves the window as it is, and the next landing on the newest rows
     * asks again.
     */
    private suspend fun followLatest(active: ConversationTimelineSubscriptionHandle) {
        if (subscription !== active || !active.needsToFollowLatest()) return
        val wasPaging = paging
        paging = true
        try {
            active.returnToLatestPage()?.let { land(active, it) }
        } finally {
            paging = wasPaging
        }
    }
}

/**
 * Projects the page into activity rows — top-level agent items, or only the rows of `threadTaskId`'s thread when it is
 * set — dropping deleted, invalidated and retention-expired records.
 */
internal fun activityHistoryRows(
    page: TimelinePageFfi,
    deletedMessageIds: Set<String>,
    nowMillis: Long = System.currentTimeMillis(),
    threadTaskId: String? = null,
    threadParents: Map<String, TimelineMessageRecordFfi> = emptyMap(),
): List<TimelineMessage> {
    val recordsById =
        if (threadTaskId == null) emptyMap() else threadParents + page.messages.associateBy { it.messageIdHex }
    return page.messages.mapNotNull { record ->
        val deleted = record.deleted || record.messageIdHex in deletedMessageIds
        val belongs =
            if (threadTaskId == null) {
                record.agentItem != null && !record.isAgentThreadRow()
            } else {
                record.isAgentThreadRow() && record.agentThreadTask(recordsById) == threadTaskId
            }
        val unavailable = deleted || record.invalidationStatus != null || isRetentionExpiredForSearch(record, nowMillis)
        if (!belongs || unavailable) {
            null
        } else {
            TimelineMessage(
                id = record.messageIdHex,
                record = TimelineProjector.toAppMessageRecord(record),
                status = MessageStatus.Received,
                projected = record,
            )
        }
    }
}
