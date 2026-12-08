@file:Suppress("MatchingDeclarationName") // The walk, its paging and its guarded return share one model.

package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What the walk to the newest edge reads and moves. [ConversationController.loadToNewestEdge] supplies the
 * conversation's paging and window; the model replay test supplies one driven by `formal/conversation-window`.
 */
internal interface NewestEdgePaging {
    /** Whether newer rows remain beyond the loaded window. */
    val hasMoreAfter: Boolean

    /** Pages newer once, true only when the page moved towards the newest edge. */
    suspend fun loadNewerPage(): Boolean

    /** Returns the window to the latest under the window guard, checking [stillWanted] once the guard is held. */
    suspend fun returnToLatest(stillWanted: () -> Boolean): Boolean

    /** Waits for a page already in flight, true when one was running. */
    suspend fun awaitPageInFlight(): Boolean
}

/**
 * The walk behind Jump to newest, a landing's return to the newest message and a send's reveal: it pages, returns
 * the window or starts waiting out a page already in flight only while [stillWanted] holds (#4918). A wait already
 * under way when [stillWanted] turns false ends with that page.
 * `formal/conversation-window/NewestEdgeWalk.tla` models it.
 */
internal suspend fun walkToNewestEdge(
    paging: NewestEdgePaging,
    stillWanted: () -> Boolean,
): Boolean =
    loadConversationTimelineToNewest(
        hasMoreAfter = { paging.hasMoreAfter },
        loadNewer = { stillWanted() && paging.loadNewerPage() },
        returnToLatest = { paging.returnToLatest(stillWanted) },
        awaitPageInFlight = { stillWanted() && paging.awaitPageInFlight() && stillWanted() },
    )

/**
 * `returnToLatestWindow` in `state/ConversationWindow.kt` past its subscription lookup: returns the window to the
 * latest under [guard] only while [stillWanted] holds once the guard is held. The model replay runs it with a real
 * [guard].
 */
internal suspend fun returnToLatestUnderGuard(
    guard: Mutex,
    stillWanted: () -> Boolean,
    hasMoreAfter: () -> Boolean,
    returnOn: suspend () -> Boolean,
): Boolean {
    guard.withLock { stillWanted() && returnOn() }
    return !hasMoreAfter()
}
