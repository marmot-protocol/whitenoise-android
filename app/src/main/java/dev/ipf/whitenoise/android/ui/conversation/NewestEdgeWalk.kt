package dev.ipf.whitenoise.android.ui.conversation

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
 * The walk behind Jump to newest, a landing's return to the newest message and a send's reveal: it pages, waits and
 * returns the window only while [stillWanted] holds. `formal/conversation-window/NewestEdgeWalk.tla` models it.
 */
internal suspend fun walkToNewestEdge(
    paging: NewestEdgePaging,
    stillWanted: () -> Boolean,
): Boolean =
    loadConversationTimelineToNewest(
        hasMoreAfter = { paging.hasMoreAfter },
        loadNewer = { stillWanted() && paging.loadNewerPage() },
        returnToLatest = { paging.returnToLatest(stillWanted) },
        awaitPageInFlight = { paging.awaitPageInFlight() && stillWanted() },
    )
