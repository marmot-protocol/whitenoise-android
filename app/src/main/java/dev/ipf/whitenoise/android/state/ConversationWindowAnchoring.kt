package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One window command whose native call finished under the active-call guard and now warms cards unlocked. */
private data class PendingWindowPageCommit(
    val handle: ConversationTimelineSubscriptionHandle,
    val page: TimelinePageFfi,
    val installedAfterCommand: InstalledConversationWindow?,
    val anchorMessageId: String? = null,
    val traceApply: Boolean = false,
)

/**
 * Returns a parked window to the latest, as asked when the reader sits on its newest message (#4805), only while the
 * window it saw at [seen] is still the handle's newest. A jump or page that installed a newer window
 * first, before the screen showed it, keeps that window: the return is skipped and asked again for the window that
 * follows. The native command runs under the active-call guard; event-card warming runs after releasing that lock so
 * explicit jumps do not queue behind passive card reads (#5784). True when the window returned.
 */
internal suspend fun ConversationController.returnParkedWindowToLatest(
    seen: ConversationWindowRevisionFfi?,
    stillWanted: () -> Boolean = { true },
): Boolean {
    val pending =
        timelineSubscriptionActiveCallMutex.withLock {
            val handle = window.readySubscription ?: return@withLock null
            val stillSeen = seen != null && handle.latestInstalledWindow()?.frame?.revision == seen
            if (!stillSeen || !ownsTimelineHandle(handle) || !stillWanted()) return@withLock null
            val latest =
                returnToLatestWithRetryBudget(handle, stillWanted, retryTransient = false) ?: return@withLock null
            PendingWindowPageCommit(
                handle = handle,
                page = latest,
                installedAfterCommand = handle.latestInstalledWindow(),
                traceApply = true,
            )
        } ?: return false
    return warmAndCommitUnlockedWindowPage(pending)
}

/**
 * Prepares the window for a send reveal or Jump to newest. A park already admitted by the active-call guard
 * finishes its native anchor first; once the guard is held, both the committed window and the handle's latest
 * installed anchor must follow the latest so a park still warming cards outside the guard still triggers a return
 * (#5784). True when the window follows the latest, or when there is no window to prepare.
 */
internal suspend fun ConversationController.ensureWindowFollowsLatest(warmEventCards: Boolean = true): Boolean {
    val subscription = timelineSubscription ?: return true
    return timelineSubscriptionActiveCallMutex.withLock {
        val handleFollowsLatest =
            subscription.latestInstalledWindow()?.let {
                it.frame.anchor.kind == ConversationAnchorKindFfi.LATEST
            } ?: window.followsLatest
        (window.followsLatest && handleFollowsLatest) ||
            (returnToLatestOn(subscription, warmEventCards = warmEventCards) && window.followsLatest)
    }
}

/**
 * Returns [handle]'s window to the latest and installs the page; callers hold the active-call guard. Teardown
 * closes a handle under that same guard, so a caller that captured it before waiting checks here that it is still
 * this controller's, before the native call and again before installing the page. True when the page was installed.
 *
 * Explicit Jump to newest passes [warmEventCards] = false so the tail commits and scrolls immediately without waiting
 * up to [LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS], then schedules the bounded card warm asynchronously after commit
 * so retained rows with evicted snapshots still warm (#5763). Automatic parked returns pass [retryTransient] = false
 * so they do not hold the shared window lock across retry delays when a reader triggers an explicit jump.
 */
internal suspend fun ConversationController.returnToLatestOn(
    handle: ConversationTimelineSubscriptionHandle,
    stillWanted: () -> Boolean = { true },
    warmEventCards: Boolean = true,
    retryTransient: Boolean = true,
): Boolean {
    val latest = returnToLatestWithRetryBudget(handle, stillWanted, retryTransient) ?: return false
    val page = if (warmEventCards) warmLaterPageEventCards(latest) else latest
    return withContext(Dispatchers.Main.immediate) {
        ownsTimelineSeam(handle).also { owned ->
            if (owned) {
                tracedPagingSection(ConversationPagingTraceSection.APPLY) {
                    applyTimelinePage(
                        page,
                        replaceWindow = false,
                        updatePagination = true,
                        reconcileNewExtendedRecords = true,
                    )
                }
                if (!warmEventCards) {
                    conversationScope?.launch { warmLaterPageEventCards(page) }
                }
            }
        }
    }
}

/**
 * Runs `returnToLatest`, retrying transient `NOT_READY` and `SUPERSEDED` answers with paging's bounded retry budget
 * when [retryTransient] is true so one race does not degrade Jump to newest into sequential forward paging (#5763).
 */
private suspend fun ConversationController.returnToLatestWithRetryBudget(
    handle: ConversationTimelineSubscriptionHandle,
    stillWanted: () -> Boolean,
    retryTransient: Boolean,
): TimelinePageFfi? {
    var outcome: TimelinePageOutcome? =
        if (ownsTimelineSeam(handle) && stillWanted()) {
            tracedPagingSection(ConversationPagingTraceSection.WINDOW) {
                withContext(Dispatchers.IO) { handle.returnToLatest() }
            }
        } else {
            null
        }
    var notReadyAttempts = 0
    var supersededAttempts = 0
    if (retryTransient) {
        while (ownsTimelineSeam(handle) && stillWanted() && outcome is TimelinePageOutcome.Unchanged) {
            val retryDelayMs =
                when (outcome.reason) {
                    ConversationWindowUnchangedReason.NOT_READY -> {
                        notReadyAttempts += 1
                        CONVERSATION_WINDOW_NOT_READY_RETRY_MS.takeIf {
                            notReadyAttempts < CONVERSATION_PAGE_NOT_READY_ATTEMPTS
                        }
                    }
                    ConversationWindowUnchangedReason.SUPERSEDED -> {
                        supersededAttempts += 1
                        CONVERSATION_WINDOW_SUPERSEDED_RETRY_MS.takeIf {
                            supersededAttempts < CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS
                        }
                    }
                    else -> null
                } ?: break
            delay(retryDelayMs)
            outcome =
                if (ownsTimelineSeam(handle) && stillWanted()) {
                    tracedPagingSection(ConversationPagingTraceSection.WINDOW) {
                        withContext(Dispatchers.IO) { handle.returnToLatest() }
                    }
                } else {
                    null
                }
        }
    }
    return (outcome as? TimelinePageOutcome.Advanced)?.page?.takeIf { ownsTimelineSeam(handle) }
}

/** Whether [subscription] is still this controller's live timeline seam, ready for a window or not. */
private fun ConversationController.ownsTimelineSeam(subscription: ConversationTimelineSubscriptionHandle): Boolean =
    synchronized(liveSubscriptionLock) { !accountTeardownRequested && timelineSubscription === subscription }

/**
 * Parks a window that follows the latest on [messageIdHex], the reader's newest visible row, once they settle in
 * history (#4805). Checked again under the active-call guard: the window must still be the following one seen at
 * [seen], and [stillWanted] must still hold, so a reader who swept back to the newest message, or a newer window,
 * is never parked by a request that waited for the lock. A row older than the window, kept on screen from earlier
 * paging, cannot anchor it, so the window parks at its own oldest row, the one nearest the reader. True when the
 * window parked.
 */
internal suspend fun ConversationController.parkFollowingWindowAt(
    messageIdHex: String,
    seen: ConversationWindowRevisionFfi?,
    stillWanted: () -> Boolean,
): Boolean {
    val pending =
        timelineSubscriptionActiveCallMutex.withLock {
            val handle = window.readySubscription ?: return@withLock null
            val installed = handle.latestInstalledWindow()
            val stillFollowing =
                seen != null &&
                    installed?.frame?.revision == seen &&
                    installed.frame.anchor.kind == ConversationAnchorKindFfi.LATEST
            val windowRows =
                installed
                    ?.page
                    ?.messages
                    .orEmpty()
                    .map { it.messageIdHex }
            val target =
                (messageIdHex.takeIf { it in windowRows } ?: windowRows.firstOrNull())
                    ?.takeIf { stillFollowing && retainsTimelineRecord(it) }
            if (target == null || !ownsTimelineHandle(handle) || !stillWanted()) return@withLock null
            val anchored = withContext(Dispatchers.IO) { handle.setVisibleAnchor(target) } ?: return@withLock null
            if (!ownsTimelineHandle(handle)) return@withLock null
            PendingWindowPageCommit(
                handle = handle,
                page = anchored,
                installedAfterCommand = handle.latestInstalledWindow(),
                anchorMessageId = target,
            )
        } ?: return false
    return warmAndCommitUnlockedWindowPage(pending)
}

/**
 * Reports [messageIdHex] as the visible anchor under the active-call guard, then warms event cards and commits
 * outside that guard so passive visible-read anchoring never stalls explicit jumps (#5784).
 */
@Suppress("ReturnCount")
internal suspend fun ConversationController.reportVisibleAnchor(
    messageIdHex: String,
    expectedSubscription: ConversationTimelineSubscriptionHandle?,
    newestWhenSeen: Boolean,
): Boolean {
    var keptNewest = false
    val pending =
        timelineSubscriptionActiveCallMutex.withLock {
            val handle = expectedSubscription ?: return@withLock null
            if (!ownsTimelineHandle(handle) || !retainsTimelineRecord(messageIdHex)) return@withLock null
            if (handle.latestInstalledWindow()?.keepsNewestInView(messageIdHex, newestWhenSeen) == true) {
                keptNewest = true
                return@withLock null
            }
            val anchored =
                withContext(Dispatchers.IO) { handle.setVisibleAnchor(messageIdHex) } ?: return@withLock null
            if (!ownsTimelineHandle(handle)) return@withLock null
            PendingWindowPageCommit(
                handle = handle,
                page = anchored,
                installedAfterCommand = handle.latestInstalledWindow(),
                anchorMessageId = messageIdHex,
            )
        }
    if (keptNewest) return true
    return pending != null && warmAndCommitUnlockedWindowPage(pending)
}

/** Whether [handle] is still this controller's live, ready timeline subscription. */
internal fun ConversationController.ownsTimelineHandle(handle: ConversationTimelineSubscriptionHandle): Boolean =
    synchronized(liveSubscriptionLock) {
        !accountTeardownRequested && timelineSubscription === handle && window.readySubscription === handle
    }

/**
 * At the row cap, MDK makes room for newer rows by shifting the anchor towards index zero. If it
 * is already there, anchoring on the current raw tail keeps the same window and restores room.
 */
internal fun InstalledConversationWindow.forwardPagingAnchor(): String? =
    page.messages.lastOrNull()?.messageIdHex?.takeIf {
        page.hasMoreAfter && page.messages.size == CONVERSATION_WINDOW_MAX_ROWS.toInt() && frame.anchor.index == 0u
    }

/** True when [other] keeps the same following/parked mode, forward availability, and message slice (#5784). */
internal fun InstalledConversationWindow.sameWindowPosition(other: InstalledConversationWindow?): Boolean {
    if (other == null) return false
    val sameFollowing =
        (frame.anchor.kind == ConversationAnchorKindFfi.LATEST) ==
            (other.frame.anchor.kind == ConversationAnchorKindFfi.LATEST)
    val sameScope = sameFollowing && page.hasMoreAfter == other.page.hasMoreAfter
    return sameScope &&
        page.messages.size == other.page.messages.size &&
        page.messages.indices.all { index ->
            page.messages[index].messageIdHex == other.page.messages[index].messageIdHex
        }
}

/**
 * Warms event cards for an already-executed native window command outside `timelineSubscriptionActiveCallMutex`, then
 * commits on the main thread unless the handle retired or a newer window command superseded it (#5784).
 */
private suspend fun ConversationController.warmAndCommitUnlockedWindowPage(pending: PendingWindowPageCommit): Boolean {
    val page = warmLaterPageEventCards(pending.page, anchorMessageId = pending.anchorMessageId)
    return withContext(Dispatchers.Main.immediate) {
        val currentInstalled = pending.handle.latestInstalledWindow()
        val superseded =
            pending.installedAfterCommand != null && currentInstalled !== pending.installedAfterCommand
        val shouldCommit = ownsTimelineHandle(pending.handle) && !superseded
        if (shouldCommit) {
            val commit: suspend () -> Unit = {
                applyTimelinePage(
                    page,
                    replaceWindow = false,
                    updatePagination = true,
                    reconcileNewExtendedRecords = true,
                )
            }
            if (pending.traceApply) {
                tracedPagingSection(ConversationPagingTraceSection.APPLY) { commit() }
            } else {
                commit()
            }
        }
        shouldCommit
    }
}
