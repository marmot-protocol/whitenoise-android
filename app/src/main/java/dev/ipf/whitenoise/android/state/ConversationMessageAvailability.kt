package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.core.ReplyNavigation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Whether an exact message was materialized, proved absent, or can be retried after a window delay. */
internal enum class MessageAvailability {
    AVAILABLE,
    MISSING,
    RETRYABLE,
}

/** Exact-message jump result before the optional legacy timeline fallback. */
internal enum class ConversationWindowJumpResult {
    AVAILABLE,
    MISSING,
    RETRYABLE,
    UNSUPPORTED,
}

/**
 * Loads one exact message without reporting a retryable window delay as a missing projection. An available message is
 * reported only once it is on screen, since every caller then looks it up among the shown rows: a page committed
 * before the conversation's first presentation is ready is indexed but held unpublished for its event cards until
 * then (#2238).
 */
internal suspend fun ConversationController.loadMessageAvailability(
    messageIdHex: String,
    maxOlderPages: Int = ReplyNavigation.MaxOlderPages,
    isCurrent: () -> Boolean = { true },
): MessageAvailability =
    materializeMessage(messageIdHex, maxOlderPages, isCurrent).also { availability ->
        if (availability == MessageAvailability.AVAILABLE) awaitEventCardHoldReleased()
    }

/** Indexes one exact message by a window jump, or by older pages where jumps are unsupported, and classifies it. */
@Suppress("ReturnCount")
private suspend fun ConversationController.materializeMessage(
    messageIdHex: String,
    maxOlderPages: Int,
    isCurrent: () -> Boolean,
): MessageAvailability {
    if (timelineRecords.containsKey(messageIdHex)) {
        return if (isMessagePublished(messageIdHex)) MessageAvailability.AVAILABLE else MessageAvailability.RETRYABLE
    }
    when (jumpWindowToMessage(messageIdHex, isCurrent)) {
        ConversationWindowJumpResult.AVAILABLE -> return MessageAvailability.AVAILABLE
        ConversationWindowJumpResult.MISSING -> return MessageAvailability.MISSING
        ConversationWindowJumpResult.RETRYABLE -> return MessageAvailability.RETRYABLE
        ConversationWindowJumpResult.UNSUPPORTED -> Unit
    }
    var loadedPageCount = 0
    while (
        ReplyNavigation.shouldLoadOlder(
            targetLoaded = timelineRecords.containsKey(messageIdHex),
            hasMoreBefore = hasMoreBefore,
            loadedPageCount = loadedPageCount,
            maxOlderPages = maxOlderPages,
        )
    ) {
        if (!isCurrent() || loadOlderPageInternal() != ConversationPageLoad.ADVANCED) break
        loadedPageCount += 1
    }
    return currentMessageAvailability(messageIdHex)
}

private fun ConversationController.currentMessageAvailability(messageIdHex: String): MessageAvailability =
    when {
        isMessagePublished(messageIdHex) -> MessageAvailability.AVAILABLE
        olderPageBlocked || hasMoreBefore || timelineRecords.containsKey(messageIdHex) -> MessageAvailability.RETRYABLE
        else -> MessageAvailability.MISSING
    }

/** Availability is actionable only once the row belongs to the published transcript. */
private fun ConversationController.isMessagePublished(id: String) = timeline.any { it.record.messageIdHex == id }

/** Compatibility boolean for callers that do not present a missing-target error themselves. */
suspend fun ConversationController.loadUntilMessageAvailable(
    messageIdHex: String,
    maxOlderPages: Int = ReplyNavigation.MaxOlderPages,
    isCurrent: () -> Boolean = { true },
): Boolean = loadMessageAvailability(messageIdHex, maxOlderPages, isCurrent) == MessageAvailability.AVAILABLE

/**
 * Brings the exact chat-list first-unread boundary into the entry window. Unlike interactive reply navigation, entry
 * positioning must not substitute a newer row after an arbitrary page cap (#2575). The opening window usually holds
 * the row already. When it does not, for example a window opened at the newest row, one exact window jump installs
 * the row; older pages remain the fallback, and their no-progress and exhaustion guards bound that traversal.
 *
 * A loaded [readAnchorMessageId] without the row proves the row stale (#3942). Older pages then keep the anchor and
 * the fresh first unread in the window, so the resolver can move the line past them, which a jump would not.
 * Limit: a stale row whose anchor is not in the opening window either is jumped to, and its line moves only once
 * newer pages load the anchor. A row MDK reports as not retained returns false at once, keeping the opening window
 * for the resolver's fallback instead of paging to the start of history.
 */
internal suspend fun ConversationController.loadConversationEntryUnreadMessageAvailable(
    messageIdHex: String,
    readAnchorMessageId: String? = null,
): Boolean {
    val anchorLoaded = readAnchorMessageId != null && timelineRecords.containsKey(readAnchorMessageId)
    if (
        !anchorLoaded &&
        !timelineRecords.containsKey(messageIdHex) &&
        jumpWindowToMessage(messageIdHex) { true } == ConversationWindowJumpResult.MISSING
    ) {
        return false
    }
    while (!timelineRecords.containsKey(messageIdHex) && hasMoreBefore) {
        if (!loadOlderPage()) break
    }
    return timelineRecords.containsKey(messageIdHex)
}

/** Recenters the active window while preserving retryable, missing and unsupported outcomes. */
private suspend fun ConversationController.jumpWindowToMessage(
    messageIdHex: String,
    isCurrent: () -> Boolean,
): ConversationWindowJumpResult =
    retryConversationWindowJump(
        subscription = timelineSubscription,
        messageIdHex = messageIdHex,
        targetLoaded = { isMessagePublished(messageIdHex) },
        isCurrent = isCurrent,
        jumpIfActive = { subscription, id -> jumpIfSubscriptionActive(subscription, id, isCurrent) },
        installPage = { page ->
            // The jumped-to window shows once its cards are read, so the landing never composes a card Loading.
            val warmed = warmLaterPageEventCards(page, anchorMessageId = messageIdHex)
            tracedPagingSection(ConversationPagingTraceSection.APPLY) {
                applyTimelinePage(
                    warmed,
                    replaceWindow = false,
                    updatePagination = true,
                    reconcileNewExtendedRecords = true,
                )
            }
            // The reader landed somewhere else in history, so an older prefetch that stood
            // down at the previous edge may ask again from here (#2727).
            automaticPaging.older.reset()
            // The jump must classify its target after the held page becomes the published transcript.
            awaitEventCardHoldReleased()
        },
    )

/** Runs one exact-message jump under the active-call guard so teardown cannot close the handle mid-call. */
private suspend fun ConversationController.jumpIfSubscriptionActive(
    subscription: ConversationTimelineSubscriptionHandle,
    messageIdHex: String,
    isCurrent: () -> Boolean,
): ConversationJumpOutcome? =
    timelineSubscriptionActiveCallMutex.withLock {
        val stillActive =
            synchronized(liveSubscriptionLock) {
                !accountTeardownRequested && timelineSubscription === subscription
            }
        if (!stillActive || !isCurrent()) return@withLock null
        runCatchingCancellable {
            tracedPagingSection(ConversationPagingTraceSection.WINDOW) {
                withContext(Dispatchers.IO) { subscription.jumpToMessage(messageIdHex) }
            }
        }.getOrNull()
    }

/**
 * Brings [match] into the subscription-owned bounded window using one exact native window jump
 * when supported (#5784), falling back to timestamp-directed paging when the seam reports
 * `UNSUPPORTED`. Stops immediately on `MISSING` or `RETRYABLE`, and re-checks [isCurrent] before
 * each step so a reader gesture or newer tap cancels traversal (#4224).
 */
@Suppress("ReturnCount")
internal suspend fun ConversationController.loadSearchResultMessageAvailable(
    match: ConversationSearchMatch,
    isCurrent: () -> Boolean = { true },
): Boolean {
    if (timelineRecords.containsKey(match.messageIdHex)) return true
    if (!isCurrent()) return false
    var jumpChecks = 0
    val jumpResult =
        jumpWindowToMessage(match.messageIdHex) {
            if (jumpChecks++ < INITIAL_JUMP_CURRENT_CHECKS) true else isCurrent()
        }
    when (jumpResult) {
        ConversationWindowJumpResult.AVAILABLE -> return true
        ConversationWindowJumpResult.MISSING,
        ConversationWindowJumpResult.RETRYABLE,
        -> return false
        ConversationWindowJumpResult.UNSUPPORTED -> Unit
    }
    var progressing = true
    var firstPage = true
    while (progressing && !timelineRecords.containsKey(match.messageIdHex)) {
        val current = firstPage || isCurrent()
        firstPage = false
        progressing = current && pageTowardSearchMatch(match)
    }
    return timelineRecords.containsKey(match.messageIdHex)
}

/** `retryConversationWindowJump` checks `isCurrent` on entry and under the active-call guard before attempt 0. */
private const val INITIAL_JUMP_CURRENT_CHECKS = 2

/** Pages the window once toward [match]; false when it is empty, has no history left that way, or made no progress. */
private suspend fun ConversationController.pageTowardSearchMatch(match: ConversationSearchMatch): Boolean {
    val order = compareBy<TimelineMessageRecordFfi>({ it.timelineAt }, { it.messageIdHex })
    val oldest = timelineRecords.values.minWithOrNull(order) ?: return false
    val newest = timelineRecords.values.maxWith(order)
    val direction =
        conversationSearchPageDirection(
            match = match,
            oldestTimelineAt = oldest.timelineAt,
            oldestMessageId = oldest.messageIdHex,
            newestTimelineAt = newest.timelineAt,
            newestMessageId = newest.messageIdHex,
            hasMoreBefore = hasMoreBefore,
            hasMoreAfter = hasMoreAfter,
        )
    return when (direction) {
        // Anchor at the oldest held row: an unanchored page at the window cap stays
        // head-anchored and trims what it just fetched, so it never reaches the match (#2873).
        ConversationSearchPageDirection.OLDER -> loadOlderPage(anchorMessageIdHex = oldest.messageIdHex)
        ConversationSearchPageDirection.NEWER -> loadNewerPage()
        null -> false
    }
}
