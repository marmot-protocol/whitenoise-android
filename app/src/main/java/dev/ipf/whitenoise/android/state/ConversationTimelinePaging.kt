package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.HostPerformanceOutcomeFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason.NOT_READY
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason.SUPERSEDED
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The timeline seam these helpers page; aliased so their signatures fit the column limit. */
internal typealias PagingHandle = ConversationTimelineSubscriptionHandle

/** Why a page was asked for; aliased for the same reason as [PagingHandle]. */
internal typealias PagingOrigin = ConversationPagingOrigin

/**
 * How many times a page waits out a not-ready window before giving up.
 *
 * MDK answers not-ready while it repairs read state and retries accepted work, which clears on its
 * own in well under a second. Four attempts spaced by [CONVERSATION_WINDOW_NOT_READY_RETRY_MS] cost
 * at most a second of the reader's time, after which a retry affordance is better than more waiting.
 */
internal const val CONVERSATION_PAGE_NOT_READY_ATTEMPTS = 4

/** Bounds one page gesture while a newer window revision replaces its quoted revision. */
internal const val CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS = 4

/** Gives the receive loop time to install the replacement before retrying a superseded command. */
internal const val CONVERSATION_WINDOW_SUPERSEDED_RETRY_MS = 50L

/** What one page attempt did, from the reader's point of view. */
internal enum class ConversationPageLoad {
    /** The window moved and new rows are on screen. */
    ADVANCED,

    /** The window answered but held no rows the timeline did not already have. */
    NO_PROGRESS,

    /** The engine did not answer before the window deadline. */
    TIMED_OUT,

    /** The engine stayed not-ready for the whole retry budget. */
    NOT_READY,

    /** The subscription was replaced or torn down while the page was in flight. */
    INACTIVE,

    /** The page threw; the reader is told and can retry. */
    FAILED,
}

/** Whether an older-history page is in flight; the older header shows its spinner for this. */
internal val ConversationController.isLoadingOlder: Boolean
    get() = pageLoadInFlight == ConversationSearchPageDirection.OLDER

/** Whether any page is in flight. Pages are serialized, so a second one waits for this to clear. */
internal val ConversationController.isLoadingPage: Boolean
    get() = pageLoadInFlight != null

/**
 * Waits for a page already in flight to finish, and is false at once when none is. A busy page answers no progress
 * without trying, so a caller that must reach an edge waits here instead of reading that answer as a finished page
 * (#4863). Cancelling the caller ends the wait; the page itself keeps running.
 * `formal/conversation-window` models this wait; change its replay fake with it.
 */
internal suspend fun ConversationController.awaitPageInFlight(): Boolean {
    if (!isLoadingPage) return false
    snapshotFlow { isLoadingPage }.first { !it }
    return true
}

/**
 * Pages the window towards older history.
 *
 * [anchorId] is the oldest row the reader can currently see. MDK places a replacement
 * relative to the window's anchor, so reporting that row first is what keeps the page from landing
 * somewhere else — see `set_visible_anchor` in MDK's window contract. It is ignored when the window
 * no longer retains the row, which is the case for optimistic rows carrying local ids MDK never
 * issued.
 *
 * [origin] decides what a page without new rows means. The reader's own request or retry is simply
 * reported. An automatic prefetch stands down through [AutomaticPagingGuards.older] instead: the
 * viewport parked on the oldest row keeps the prefetch condition true, and each finished page
 * re-evaluates it, so without the guard an engine that still claims older history it cannot deliver
 * would be asked again the moment it answered, keeping the header spinner on for good (#2727).
 */
@Suppress("TooGenericExceptionCaught", "ReturnCount", "LongMethod")
internal suspend fun ConversationController.loadOlderPageInternal(
    anchorId: String? = null,
    origin: PagingOrigin = PagingOrigin.EXPLICIT,
): ConversationPageLoad {
    if (!hasMoreBefore || isLoadingPage) return ConversationPageLoad.NO_PROGRESS
    val automatic = origin == ConversationPagingOrigin.AUTOMATIC
    if (automatic && automaticPaging.older.blocked) return ConversationPageLoad.NO_PROGRESS
    val subscription = timelineSubscription ?: return ConversationPageLoad.INACTIVE
    val priorMessageIds = timelineRecords.keys.toSet()
    val priorOldestId = timeline.firstOrNull()?.id
    // Opportunistic work must not dismiss an unrelated explicit navigation failure.
    beginPageLoad(ConversationSearchPageDirection.OLDER, origin)
    val trace = PerformanceDiagnostics.begin(PerformanceOperation.CHAT_HISTORY_PAGE)
    val startedMs = SystemClock.elapsedRealtime()
    val hostAttempt = appState.beginHostPerformance(HostPerformanceOperationFfi.TIMELINE_PAGE)
    return try {
        // The subscription's paginate_backwards extends the runtime's
        // materialized window backwards by `count` and returns the new
        // authoritative window — already deduped, sorted, head-anchored,
        // and cap-trimmed. We render it by extending the current window.
        val outcome = pageOlderIfActive(subscription, anchorId, trace, origin)
        when (outcome) {
            null -> ConversationPageLoad.INACTIVE
            is TimelinePageOutcome.Unchanged ->
                unchangedPageLoad(outcome, ConversationSearchPageDirection.OLDER, origin, priorOldestId)
            is TimelinePageOutcome.Advanced -> {
                // Outside the paging lock and before the apply timing: the page's cards are read first (#2238).
                val olderPage = warmLaterPageEventCards(outcome.page)
                val appliedAtMs = SystemClock.elapsedRealtime()
                var committed = false
                tracedPagingSection(ConversationPagingTraceSection.APPLY) {
                    measureHostPerformanceCommit(
                        appState.beginHostPerformance(HostPerformanceOperationFfi.TIMELINE_APPLY),
                    ) { onCommitted ->
                        applyTimelinePage(
                            olderPage,
                            replaceWindow = false,
                            updatePagination = true,
                            onCommitted = {
                                committed = true
                                onCommitted()
                            },
                        )
                    }
                }
                if (!committed) {
                    ConversationPageLoad.INACTIVE
                } else {
                    hasLoadedOlderPages = true
                    clearRecoveredPageFailure(ConversationSearchPageDirection.OLDER)
                    protectedTimelineMessageIds.clear()
                    protectedTimelineMessageIds.addAll(timelineRecords.keys)
                    trace.recordPhase(
                        phase = PerformancePhase.PAGE_APPLY,
                        startedMs = appliedAtMs,
                        count = outcome.page.messages.size,
                    )
                    progressPageLoad(priorMessageIds)
                }
            }
        }.also { load ->
            trace.recordCompletion(load, startedMs)
            hostAttempt.complete(load.hostOutcome())
            settleOlderPrefetchGuard(load, automatic && outcome is TimelinePageOutcome.Advanced)
        }
    } catch (cancel: CancellationException) {
        // A cancelled page used to leave no trace at all, so a tester could not tell it from one
        // still waiting on the engine. `INACTIVE` closes it as `dropped`.
        trace.recordCompletion(ConversationPageLoad.INACTIVE, startedMs)
        hostAttempt.cancel()
        throw cancel
    } catch (throwable: Throwable) {
        trace.recordCompletion(ConversationPageLoad.FAILED, startedMs)
        hostAttempt.failure()
        reportPageFailure(ConversationSearchPageDirection.OLDER, throwable, origin)
        ConversationPageLoad.FAILED
    } finally {
        pageLoadInFlight = null
    }
}

/**
 * Feeds one older page to the automatic prefetch guard: rows that arrived release it in every
 * case, while an automatic page the engine answered with a window holding nothing older counts
 * against it. Automatic failures use the same quiet guard; explicit navigation retains its retry.
 */
private fun ConversationController.settleOlderPrefetchGuard(
    load: ConversationPageLoad,
    answeredAutomatically: Boolean,
) {
    when {
        load == ConversationPageLoad.ADVANCED -> automaticPaging.older.reset()
        answeredAutomatically && load == ConversationPageLoad.NO_PROGRESS ->
            automaticPaging.older.recordFailure(timelineSubscription?.latestWindowFrame()?.revision)
    }
}

/**
 * Pages the window towards newer history, back down to the live tail.
 *
 * [origin] decides what a failure means. An explicit navigation or retry keeps the bottom-edge
 * retry affordance it has always had. An automatic prefetch — the viewport drifting to the newest
 * edge, which a successful send does on its own — recovers quietly instead: the loaded
 * conversation and the sent message are already correct, so the reader is told nothing, the
 * failure is logged with its privacy-safe operation code, and [AutomaticPagingGuards.newer] bounds
 * the retries so the effect cannot re-issue the page on every layout pass (#2764).
 * `formal/conversation-window` models its in-flight check and guard use; change its replay fake with them.
 */
@Suppress("TooGenericExceptionCaught", "ReturnCount")
internal suspend fun ConversationController.loadNewerPageInternal(
    origin: PagingOrigin,
    warmEventCards: Boolean = true,
): ConversationPageLoad {
    val subscription = timelineSubscription
    if (!hasMoreAfter || isLoadingPage) return ConversationPageLoad.NO_PROGRESS
    if (subscription == null) return ConversationPageLoad.INACTIVE
    val automatic = origin == ConversationPagingOrigin.AUTOMATIC
    if (automatic && automaticPaging.newer.blocked) return ConversationPageLoad.NO_PROGRESS
    val priorMessageIds = timelineRecords.keys.toSet()
    // An opportunistic page must not clear a failure the reader can still act on; it clears only
    // the matching newer-page failure, and only once newer rows have actually arrived.
    beginPageLoad(ConversationSearchPageDirection.NEWER, origin)
    val trace = PerformanceDiagnostics.begin(PerformanceOperation.CHAT_HISTORY_PAGE)
    val startedMs = SystemClock.elapsedRealtime()
    val hostAttempt = appState.beginHostPerformance(HostPerformanceOperationFfi.TIMELINE_PAGE)
    return try {
        var installedAfterPage: InstalledConversationWindow? = null
        val outcome = pageNewerIfActive(subscription, origin, trace) { installedAfterPage = it }
        when (outcome) {
            null -> ConversationPageLoad.INACTIVE
            is TimelinePageOutcome.Unchanged ->
                unchangedPageLoad(outcome, ConversationSearchPageDirection.NEWER, origin)
            is TimelinePageOutcome.Advanced ->
                applyNewerPage(outcome.page, priorMessageIds, trace, warmEventCards, installedAfterPage)
        }.also { load ->
            if (automatic && load == ConversationPageLoad.INACTIVE) {
                automaticPaging.newer.recordInterruptedRequest()
            }
            trace.recordCompletion(load, startedMs)
            hostAttempt.complete(load.hostOutcome())
        }
    } catch (cancel: CancellationException) {
        trace.recordCompletion(ConversationPageLoad.INACTIVE, startedMs)
        hostAttempt.cancel()
        throw cancel
    } catch (throwable: Throwable) {
        trace.recordCompletion(ConversationPageLoad.FAILED, startedMs)
        hostAttempt.failure()
        reportPageFailure(ConversationSearchPageDirection.NEWER, throwable, origin)
        ConversationPageLoad.FAILED
    } finally {
        pageLoadInFlight = null
    }
}

/** Maps the page contract onto MDK's bounded terminal vocabulary. */
private fun ConversationPageLoad.hostOutcome(): HostPerformanceOutcomeFfi =
    when (this) {
        ConversationPageLoad.ADVANCED,
        ConversationPageLoad.NO_PROGRESS,
        -> HostPerformanceOutcomeFfi.SUCCESS
        ConversationPageLoad.TIMED_OUT -> HostPerformanceOutcomeFfi.TIMEOUT
        ConversationPageLoad.INACTIVE -> HostPerformanceOutcomeFfi.CANCELLED
        ConversationPageLoad.NOT_READY -> HostPerformanceOutcomeFfi.UNAVAILABLE
        ConversationPageLoad.FAILED -> HostPerformanceOutcomeFfi.FAILURE
    }

/**
 * Folds a newer page in and settles the state a forward advance clears: the recovered failure, the
 * automatic-paging budget and the protected-row set. Returns [ConversationPageLoad.INACTIVE] when a
 * newer generation superseded the commit.
 */
@Suppress("ReturnCount")
private suspend fun ConversationController.applyNewerPage(
    page: TimelinePageFfi,
    priorMessageIds: Set<String>,
    trace: PerformanceTrace?,
    warmEventCards: Boolean = true,
    installedAfterPage: InstalledConversationWindow? = null,
): ConversationPageLoad {
    // Outside the paging lock and before the apply timing: the page's cards are read first (#2238),
    // except explicit jump walks that commit immediately and warm asynchronously post-commit (#5784).
    val newerPage = if (warmEventCards) warmLaterPageEventCards(page) else page
    val currentInstalled = timelineSubscription?.latestInstalledWindow()
    if (installedAfterPage != null && !installedAfterPage.sameWindowPosition(currentInstalled)) {
        return ConversationPageLoad.INACTIVE
    }
    val appliedAtMs = SystemClock.elapsedRealtime()
    var committed = false
    tracedPagingSection(ConversationPagingTraceSection.APPLY) {
        measureHostPerformanceCommit(
            appState.beginHostPerformance(HostPerformanceOperationFfi.TIMELINE_APPLY),
        ) { onCommitted ->
            applyTimelinePage(
                newerPage,
                replaceWindow = false,
                updatePagination = true,
                reconcileNewExtendedRecords = true,
                onCommitted = {
                    committed = true
                    onCommitted()
                },
            )
        }
    }
    if (!committed) return ConversationPageLoad.INACTIVE
    if (!warmEventCards) {
        conversationScope?.launch { warmLaterPageEventCards(newerPage) }
    }
    clearRecoveredPageFailure(ConversationSearchPageDirection.NEWER)
    // The collector already consumed this request. A same-edge reply must not reissue it.
    automaticPaging.newer.reset(renewDemand = false)
    protectedTimelineMessageIds.clear()
    if (hasLoadedOlderPages) {
        protectedTimelineMessageIds.addAll(timelineRecords.keys)
    }
    trace.recordPhase(phase = PerformancePhase.PAGE_APPLY, startedMs = appliedAtMs, count = page.messages.size)
    return progressPageLoad(priorMessageIds)
}

/**
 * "Made progress" = the window grew OR shifted to include ids the timeline did not hold. A page
 * returns a bounded, cap-trimmed full window, so its size can stay constant while its content still
 * advances.
 */
private fun ConversationController.progressPageLoad(priorMessageIds: Set<String>): ConversationPageLoad {
    val advanced =
        timelineRecords.size > priorMessageIds.size ||
            timelineRecords.keys.any { it !in priorMessageIds }
    return if (advanced) ConversationPageLoad.ADVANCED else ConversationPageLoad.NO_PROGRESS
}

/**
 * Reports the reader's oldest visible row, then pages older from the revision that report returns. A window that no
 * longer reaches the oldest row shown moves there instead, which brings the rows around it.
 *
 * Both calls stay inside the active-call mutex so a teardown cannot close the native handle between
 * them, and both re-check that this subscription is still the controller's.
 */
private suspend fun ConversationController.pageOlderIfActive(
    handle: PagingHandle,
    anchorId: String?,
    trace: PerformanceTrace? = null,
    origin: PagingOrigin = PagingOrigin.EXPLICIT,
): TimelinePageOutcome? =
    timelineSubscriptionActiveCallMutex.withLock {
        if (!retainsSubscription(handle)) return@withLock null
        val waitForNotReady = origin != PagingOrigin.AUTOMATIC
        if (oldestShownRowOutsideWindow(handle) != null) {
            val moved =
                timedWindowCommand(trace) {
                    pageWithRetryBudget(handle, waitForNotReady) { moveToOldestShownRow(handle) }
                }
            if (moved != null || !retainsSubscription(handle)) return@withLock moved
        }
        if (anchorId != null && retainsTimelineRecord(anchorId)) {
            val anchorStartedMs = SystemClock.elapsedRealtime()
            val anchored = withContext(Dispatchers.IO) { handle.setVisibleAnchor(anchorId) }
            trace.recordPhase(PerformancePhase.PAGE_ANCHOR, anchorStartedMs, PerformanceLayer.FFI)
            // Re-check before folding anything in, not after. Reconnect reassigns the subscription
            // under liveSubscriptionLock rather than this mutex, so the IO hop above can return a
            // window belonging to a handle this controller has already replaced; applying it first
            // would put a stale window on screen until the new subscription's snapshot lands.
            if (!retainsSubscription(handle)) return@withLock null
            if (anchored != null) {
                // New or edited card rows still warm before this window publishes. Refreshing the unchanged
                // row that triggered automatic paging can wait for the real older page outside this lock.
                val anchoredPage =
                    eventCardPresentation.warmLaterPageEventCards(
                        anchored,
                        anchorMessageId = anchorId,
                        skipUnchangedAnchor = origin == PagingOrigin.AUTOMATIC,
                    )
                if (!retainsSubscription(handle)) return@withLock null
                measureHostPerformanceCommit(
                    appState.beginHostPerformance(HostPerformanceOperationFfi.TIMELINE_APPLY),
                ) { onCommitted ->
                    applyTimelinePage(
                        anchoredPage,
                        replaceWindow = false,
                        updatePagination = true,
                        onCommitted = onCommitted,
                    )
                }
            }
        }
        // Time the window command from here, not from the caller's start: page_window is documented
        // as the engine answering, and anchoring is already its own phase.
        timedWindowCommand(trace) {
            pageWithRetryBudget(handle, waitForNotReady) {
                withContext(Dispatchers.IO) { handle.paginateBackwards(ConversationTimelinePageLimit) }
            }
        }
    }

/**
 * Pages newer under the same active-call guard, acquiring the lock per native attempt so retry
 * backoff sleeps do not block explicit Jump to newest or target jumps, and stopping retries if a
 * newer navigation replaced the window or paused automatic paging while sleeping (#5784).
 */
private suspend fun ConversationController.pageNewerIfActive(
    handle: PagingHandle,
    origin: PagingOrigin,
    trace: PerformanceTrace? = null,
    onInstalledAfterPage: ((InstalledConversationWindow?) -> Unit)? = null,
): TimelinePageOutcome? {
    if (!retainsSubscription(handle)) return null
    var initialInstalled: InstalledConversationWindow? = null
    var attempted = false
    return timedWindowCommand(trace) {
        pageWithRetryBudget(handle) {
            timelineSubscriptionActiveCallMutex.withLock {
                if (!retainsSubscription(handle)) return@withLock null
                val currentInstalled = handle.latestInstalledWindow()
                val replacedWindow = initialInstalled?.sameWindowPosition(currentInstalled) == false
                val pausedAutomatic =
                    origin == PagingOrigin.AUTOMATIC && automaticPaging.pausedForExplicitNavigation
                if (attempted && (replacedWindow || pausedAutomatic)) return@withLock null
                if (!attempted) {
                    initialInstalled = currentInstalled
                    attempted = true
                }
                withContext(Dispatchers.IO) { handle.paginateForwards(ConversationTimelinePageLimit) }.also {
                    if (it is TimelinePageOutcome.Advanced) {
                        onInstalledAfterPage?.invoke(handle.latestInstalledWindow())
                    }
                }
            }
        }
    }
}

/**
 * Runs one page, waiting out not-ready and superseded windows for bounded budgets.
 *
 * Automatic older prefetch returns not-ready immediately and waits for a successful replacement,
 * as MDK requires. Existing explicit/newer callers retain their bounded retry policy. Every IO
 * return checks ownership, including the final attempt, so a retired handle cannot commit rows.
 */
private suspend fun ConversationController.pageWithRetryBudget(
    handle: PagingHandle,
    waitForNotReady: Boolean = true,
    attempt: suspend () -> TimelinePageOutcome?,
): TimelinePageOutcome? {
    var outcome = attempt()
    var notReadyAttempts = 0
    var supersededAttempts = 0
    while (retainsSubscription(handle) && outcome is TimelinePageOutcome.Unchanged) {
        val retryDelayMs =
            when (outcome.reason) {
                NOT_READY -> {
                    notReadyAttempts += 1
                    CONVERSATION_WINDOW_NOT_READY_RETRY_MS.takeIf {
                        waitForNotReady && notReadyAttempts < CONVERSATION_PAGE_NOT_READY_ATTEMPTS
                    }
                }
                SUPERSEDED -> {
                    supersededAttempts += 1
                    CONVERSATION_WINDOW_SUPERSEDED_RETRY_MS.takeIf {
                        supersededAttempts < CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS
                    }
                }
                else -> null
            } ?: break
        delay(retryDelayMs)
        outcome = if (retainsSubscription(handle)) attempt() else null
    }
    return outcome.takeIf { retainsSubscription(handle) }
}

/** Whether this subscription is still the controller's live one and the account is not tearing down. */
private fun ConversationController.retainsSubscription(handle: PagingHandle): Boolean =
    synchronized(liveSubscriptionLock) {
        !accountTeardownRequested && timelineSubscription === handle
    }
