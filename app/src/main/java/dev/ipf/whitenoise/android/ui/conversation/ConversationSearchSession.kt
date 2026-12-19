package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first

/** Restores a retained bookmark first, then recovers it if a page already under way evicts it. */
internal suspend fun returnToSearchBookmark(
    isAnchorLoaded: () -> Boolean,
    isLoadingPage: () -> Boolean,
    stillWanted: () -> Boolean,
    loadMatch: suspend () -> Boolean,
    restore: suspend () -> Boolean,
) {
    if (!stillWanted()) return
    val restored = isAnchorLoaded() && restore()
    if (restored && stillWanted() && isLoadingPage()) snapshotFlow(isLoadingPage).first { !it }
    if (!stillWanted() || isAnchorLoaded()) return
    pageBackForSearchReturn(isLoadingPage, stillWanted) { isAnchorLoaded() || loadMatch() }
    if (stillWanted() && isAnchorLoaded()) restore()
}

/**
 * Pages back when the saved row is absent. If a prefetch already holds the pager, wait for it before calling
 * [loadMatch]. A missing row with an idle pager ends after one failed attempt. Once [stillWanted] turns false,
 * no further page is requested.
 */
internal suspend fun pageBackForSearchReturn(
    isLoadingPage: () -> Boolean,
    stillWanted: () -> Boolean,
    loadMatch: suspend () -> Boolean,
): Boolean {
    var attempts = 0
    var available = false
    do {
        snapshotFlow(isLoadingPage).first { !it }
        if (!stillWanted()) break
        available = loadMatch()
        attempts += 1
    } while (!available && isLoadingPage() && attempts < SEARCH_RETURN_PAGE_ATTEMPTS)
    return available
}

/** Bounds the waits behind other pages, so a reader whose prefetch keeps restarting is not chased forever. */
private const val SEARCH_RETURN_PAGE_ATTEMPTS = 3
