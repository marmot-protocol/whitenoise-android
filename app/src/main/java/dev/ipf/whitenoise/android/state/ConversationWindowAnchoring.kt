package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Returns a parked window to the latest, as asked when the reader sits on its newest message (#4805), only while the
 * window it saw at [seen] is still the handle's newest. A jump or page that installed a newer window
 * first, before the screen showed it, keeps that window: the return is skipped and asked again for the window that
 * follows. Runs under the active-call guard, like those commands, so neither can land between the check and the
 * return, and [stillWanted] is asked again there, so a reader who left the newest message while it waited keeps the
 * parked window. True when the window returned.
 */
internal suspend fun ConversationController.returnParkedWindowToLatest(
    seen: ConversationWindowRevisionFfi?,
    stillWanted: () -> Boolean = { true },
): Boolean =
    timelineSubscriptionActiveCallMutex.withLock {
        val handle = window.readySubscription ?: return@withLock false
        val stillSeen = seen != null && handle.latestInstalledWindow()?.frame?.revision == seen
        stillSeen && ownsTimelineHandle(handle) && stillWanted() && returnToLatestOn(handle)
    }

/**
 * Prepares the newest edge for a send's reveal (#4805). Under the active-call guard, so a park already in flight
 * finishes first; a window that then does not follow the latest returns to it, and a return MDK did not answer is not
 * success. True when the window follows the latest, or when there is no window to prepare.
 */
internal suspend fun ConversationController.followLatestForSend(): Boolean {
    val subscription = timelineSubscription ?: return true
    return timelineSubscriptionActiveCallMutex.withLock {
        window.followsLatest || (returnToLatestOn(subscription) && window.followsLatest)
    }
}

/**
 * Returns [handle]'s window to the latest and installs the page; callers hold the active-call guard. Teardown
 * closes a handle under that same guard, so a caller that captured it before waiting checks here that it is still
 * this controller's, before the native call and again before installing the page. True when the page was installed.
 */
internal suspend fun ConversationController.returnToLatestOn(handle: ConversationTimelineSubscriptionHandle): Boolean {
    val latest =
        if (ownsTimelineSeam(handle)) {
            tracedPagingSection(ConversationPagingTraceSection.WINDOW) {
                withContext(Dispatchers.IO) { handle.returnToLatest() }
            }
        } else {
            null
        }
    val page = latest?.let { warmLaterPageEventCards(it) } ?: return false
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
            }
        }
    }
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
): Boolean =
    timelineSubscriptionActiveCallMutex.withLock {
        val handle = window.readySubscription ?: return@withLock false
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
        if (target == null || !ownsTimelineHandle(handle)) return@withLock false
        stillWanted() && anchorWindowAt(handle, target)
    }

/** Whether [handle] is still this controller's live, ready timeline subscription. */
internal fun ConversationController.ownsTimelineHandle(handle: ConversationTimelineSubscriptionHandle): Boolean =
    synchronized(liveSubscriptionLock) {
        !accountTeardownRequested && timelineSubscription === handle && window.readySubscription === handle
    }

/**
 * Anchors [handle]'s window on [messageIdHex] and installs the re-centred page; callers hold the active-call guard.
 * Its card rows are read before it shows (#2238), only when it brings ones not on screen, typically 23–36 ms and at
 * most the card budget. True when the page was installed.
 */
internal suspend fun ConversationController.anchorWindowAt(
    handle: ConversationTimelineSubscriptionHandle,
    messageIdHex: String,
): Boolean {
    val anchored = withContext(Dispatchers.IO) { handle.setVisibleAnchor(messageIdHex) }
    if (anchored == null || !ownsTimelineHandle(handle)) return false
    val page = warmLaterPageEventCards(anchored, anchorMessageId = messageIdHex)
    return withContext(Dispatchers.Main.immediate) {
        // The native call is IO; installing its page is a main-thread commit, and its owner may have retired.
        ownsTimelineHandle(handle).also { owned ->
            if (owned) {
                applyTimelinePage(
                    page,
                    replaceWindow = false,
                    updatePagination = true,
                    reconcileNewExtendedRecords = true,
                )
            }
        }
    }
}
