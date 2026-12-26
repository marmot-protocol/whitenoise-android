package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * Reports the window's oldest row as the visible anchor before an Older request, as the chat does before it pages, and
 * returns the anchored page. MDK pages a window at its row limit only past a newly reported anchor, so without this
 * the request returns the same rows (#6156). The newest row of a window that follows the latest is never anchored,
 * since that would hold back live rows. Null when nothing was anchored.
 */
internal suspend fun ConversationTimelineSubscriptionHandle.anchorOldestRowBeforeOlder(): TimelinePageFfi? {
    val installed = latestInstalledWindow() ?: return null
    val oldest = installed.page.messages.firstOrNull() ?: return null
    if (installed.keepsNewestInView(oldest.messageIdHex, newestWhenSeen = false)) return null
    return setVisibleAnchor(oldest.messageIdHex)
}

/**
 * Whether the installed window shows the newest rows without following the latest. MDK stops following after any
 * anchor, page or jump until `returnToLatest`, so a full window would hold each new row back as more after (#6156).
 * False for a window with newer rows still to show, and for seams without a window.
 */
internal fun ConversationTimelineSubscriptionHandle.needsToFollowLatest(): Boolean {
    val installed = latestInstalledWindow() ?: return false
    return !installed.page.hasMoreAfter && installed.frame.anchor.kind != ConversationAnchorKindFfi.LATEST
}

/** Returns the window to the latest, giving the new page, or null when MDK did not move it or the command failed. */
internal suspend fun ConversationTimelineSubscriptionHandle.returnToLatestPage(): TimelinePageFfi? =
    (runCatchingCancellable { returnToLatest() }.getOrNull() as? TimelinePageOutcome.Advanced)?.page
