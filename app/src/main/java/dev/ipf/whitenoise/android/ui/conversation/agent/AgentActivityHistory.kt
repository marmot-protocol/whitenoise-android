@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.isUsableAgentSession
import dev.ipf.whitenoise.android.state.latestAgentSession
import dev.ipf.whitenoise.android.state.openTimelineWithFallback
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.StateAction
import dev.ipf.whitenoise.android.ui.common.StateContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    val scope = rememberCoroutineScope()
    LaunchedEffect(history) {
        history.collect { openLatestAgentActivity(appState, controller, account) }
    }

    val page = history.page
    val subagentTask = rememberSubagentThreadTask(controller, page, threadTaskId)
    ObserveAgentSettlements(controller, LocalAgentRequestProgress.current, page?.messages.orEmpty(), subagentTask)
    val threadParents = rememberAgentThreadParents(controller, page, threadTaskId)
    val deleted = controller.deletedMessageIds
    val rows =
        remember(page, deleted, threadTaskId, threadParents) {
            page
                ?.let { activityHistoryRows(it, deleted, threadTaskId = threadTaskId, threadParents = threadParents) }
                .orEmpty()
        }
    subagentTask?.let { AgentSubagentThreadHeader(it, appState, controller, readOnly) }
    if (rows.isNotEmpty()) {
        val sessions =
            if (threadTaskId == null) activeAgentSessions(history, appState, controller, account) else emptyMap()
        key(threadTaskId) {
            AgentActivityList(
                rows,
                appState,
                controller,
                readOnly,
                activeSessions = sessions,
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
            scope.launch {
                if (!history.move(older)) {
                    controller.presentConversationTransient(
                        R.string.agent_activity_page_failed,
                        TransientNoticeKind.Information,
                    )
                }
            }
        }
    }
}

/**
 * Maps each agent that has a usable session row on the visible page to its latest session message id, re-reading after
 * relevant runtime events and returning an empty map until the first read finishes.
 */
@Composable
private fun activeAgentSessions(
    history: ActivityHistoryWindow,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
): Map<String, String> {
    val visible = history.page?.sessionRows().orEmpty()
    if (visible.isEmpty()) return emptyMap()
    val group = controller.group.groupIdHex
    val changes = remember(controller, account, group) { Channel<Unit>(Channel.CONFLATED) }
    // Kept across page changes, so a failed read after one keeps the ids of senders still visible.
    var selected by remember(changes) { mutableStateOf(emptyMap<String, String>()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(changes, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            observeAgentSessionChanges(controller, account, group, changes)
        }
    }
    LaunchedEffect(changes, visible, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val senders = visible.map { it.first }.toSet()
            agentSessionReads(changes, refresh = false, { appState.readActiveAgentSessions(account, group, senders) }) {
                selected = it
            }
        }
    }
    return remember(selected, visible) { selected.filterKeys { sender -> visible.any { it.first == sender } } }
}

/**
 * Reads the latest usable session id for each sender on the Marmot I/O dispatcher, omitting agents without one; null
 * if the read fails.
 */
private suspend fun WhiteNoiseAppState.readActiveAgentSessions(
    account: String,
    group: String,
    senders: Set<String>,
): Map<String, String>? =
    runCatchingCancellable {
        marmotIo {
            senders
                .mapNotNull { agent ->
                    latestAgentSession(account, group, agent)?.let { agent to it.messageIdHex }
                }.toMap()
        }
    }.getOrNull()

/**
 * Publishes [read] at once, or after [AGENT_SESSION_REFRESH_MS] when [refresh], and again that long after each request
 * on [changes]. A failed read publishes nothing and is retried with the selector's backoff, or sooner on a request, so
 * the last result stays until a read succeeds.
 */
internal suspend fun <T : Any> agentSessionReads(
    changes: ReceiveChannel<Unit>,
    refresh: Boolean,
    read: suspend () -> T?,
    publish: (T) -> Unit,
) {
    if (refresh) delay(AGENT_SESSION_REFRESH_MS)
    var retry = AGENT_SELECTOR_RETRY_MS
    while (true) {
        val result = read()
        val next =
            if (result != null) {
                publish(result)
                retry = AGENT_SELECTOR_RETRY_MS
                changes.receiveCatching()
            } else {
                withTimeoutOrNull(retry) { changes.receiveCatching() }
                    .also { retry = (retry * 2).coerceAtMost(AGENT_SELECTOR_RETRY_MAX_MS) }
            }
        if (next?.isClosed == true) return
        if (next != null) delay(AGENT_SESSION_REFRESH_MS)
    }
}

/** The bounded history window can omit a newer session and its subsequent deletion. */
internal suspend fun observeAgentSessionChanges(
    controller: ConversationController,
    account: String,
    group: String,
    changes: Channel<Unit>,
) = withContext(Dispatchers.IO) {
    while (true) {
        val stream =
            withContext(NonCancellable) {
                runCatchingCancellable { controller.runtimeEventStreamOpener() }.getOrNull()
            }
        try {
            currentCoroutineContext().ensureActive()
            if (stream != null) {
                changes.trySend(Unit)
                runCatchingCancellable {
                    while (true) {
                        val event = stream.next() ?: break
                        if (event.affectsAgentSessions(account, group)) changes.trySend(Unit)
                    }
                }
            }
        } finally {
            stream?.let { withContext(NonCancellable) { runCatching { it.destroy() } } }
        }
        delay(AGENT_SESSION_STREAM_RETRY_MS)
    }
}

/**
 * True when the event is a projection update for this account and group that adds, removes or upserts a row which could
 * be a session item, so callers should re-read sessions.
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
 * True for agent item rows whose type is `session` or not yet decoded, the only rows that can change the latest
 * session.
 */
private fun TimelineMessageRecordFfi.mayChangeAgentSession(): Boolean {
    val type = agentItem?.itemType
    return kind == AgentItemReader.ITEM_KIND && (type == null || type == "session")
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

internal const val AGENT_SESSION_REFRESH_MS = 250L
private const val AGENT_SESSION_STREAM_RETRY_MS = 5_000L

/** Lists each usable session row on the page as a (sender, message id) pair, in page order. */
private fun TimelinePageFfi.sessionRows(): List<Pair<String, String>> =
    messages.filter(TimelineMessageRecordFfi::isUsableAgentSession).map { it.sender to it.messageIdHex }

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

internal class ActivityHistoryWindow {
    private var subscription: ConversationTimelineSubscriptionHandle? = null
    var page by mutableStateOf<TimelinePageFfi?>(null)
        private set
    var paging by mutableStateOf(false)
        private set
    var disconnected by mutableStateOf(false)
        private set

    /**
     * Opens the subscription and installs each window it emits until the stream ends or the caller is cancelled, then
     * releases the handle and marks the window disconnected.
     */
    suspend fun collect(open: suspend () -> ConversationTimelineSubscriptionHandle) {
        runCatchingCancellable {
            // Keep ownership of the native handle if the sheet closes during open.
            val active = withContext(NonCancellable) { open() }
            subscription = active
            try {
                currentCoroutineContext().ensureActive()
                active.snapshot()?.let { install(active, it) }
                while (true) {
                    val replacement = active.nextWindow() ?: break
                    install(active, replacement)
                }
            } finally {
                subscription = null
                page = null
                release(active)
            }
        }
        disconnected = true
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
     * Paginates the active subscription and installs the advanced page, returning false when the request fails or does
     * not advance.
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
                        active.paginateBackwards(CONVERSATION_WINDOW_MAX_ROWS / 2u)
                    } else {
                        active.paginateForwards(CONVERSATION_WINDOW_MAX_ROWS / 2u)
                    }
                }.getOrNull()
            return when (result) {
                is TimelinePageOutcome.Advanced -> {
                    install(active, result.page)
                    true
                }
                else -> false
            }
        } finally {
            paging = false
        }
    }

    /**
     * Shows the subscription's latest installed window, falling back to `replacement`, and ignores pages from a
     * subscription that has since been replaced.
     */
    private fun install(
        active: ConversationTimelineSubscriptionHandle,
        replacement: TimelinePageFfi,
    ) {
        if (subscription !== active) return
        page = active.latestInstalledWindow()?.page ?: replacement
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
