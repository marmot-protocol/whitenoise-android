package dev.ipf.whitenoise.android.ui.conversation

/**
 * Whether a window that already holds the newest message should return to the latest.
 *
 * MDK adds new rows only to a window that follows the latest. One opened at the first unread message, or moved by
 * paging, holds them back and reports more after until it is told to return. A reader on the newest message would
 * then see their own send and every arrival held back for a newer-page round trip, with Jump to newest offered over
 * it (#4805). With no more after, the parked window already ends at the newest message, so returning keeps the
 * same rows. The newest message must be on screen: a reader in history keeps the parked window, whose oldest rows a
 * live window would trim as new ones arrive.
 */
internal fun shouldReturnToLatestWindow(
    anchored: Boolean,
    hasMoreAfter: Boolean,
    pageInFlight: Boolean,
    windowFollowsLatest: Boolean,
    newestMessageVisible: Boolean,
): Boolean = anchored && !hasMoreAfter && !pageInFlight && !windowFollowsLatest && newestMessageVisible
