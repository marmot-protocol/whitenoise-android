@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TransientNoticeKind

/** One landed Older page, keyed by the list row that was at the top before the request. */
internal class OlderPageLanding(
    val previousTopKey: Any,
)

/**
 * Carries an Older page from the sheet's paging control to its list. The list keys rows by identity, so when the row
 * at the top survives the page it holds its place and the older rows land out of view above it (#6156).
 */
@Stable
internal class OlderPageReveal {
    /** The list this reveal reads and scrolls, attached by [RevealOlderRows]. */
    internal var listState: LazyListState? = null

    /** The newest landed page the list has not yet revealed. */
    var landing by mutableStateOf<OlderPageLanding?>(null)
        private set

    /** Key of the list's top row, read just before an Older request. */
    fun topKey(): Any? = listState?.firstVisibleRow()?.key

    /** Asks the list to reveal the rows above [previousTopKey], when there was a top row. */
    fun landed(previousTopKey: Any?) {
        landing = previousTopKey?.let(::OlderPageLanding)
    }

    /** Clears [landing] once the list has handled it, unless a newer page replaced it meanwhile. */
    fun handled(done: OlderPageLanding) {
        if (landing === done) landing = null
    }
}

/**
 * Pages the history window and, after an Older page lands, asks the list to reveal the rows above the previous top
 * row. A request that fails tells the person the page could not load.
 */
internal suspend fun ActivityHistoryWindow.pageAndReveal(
    older: Boolean,
    reveal: OlderPageReveal,
    controller: ConversationController,
) {
    val topKey = if (older) reveal.topKey() else null
    val before = page
    if (!move(older)) {
        controller.presentConversationTransient(R.string.agent_activity_page_failed, TransientNoticeKind.Information)
    } else if (older && page !== before) {
        reveal.landed(topKey)
    }
}

/**
 * After an Older page lands with the previous top row still loaded and still at the top, scrolls the list back so that
 * row's top sits [OLDER_REVEAL_VIEWPORT_SHARE] of the way down the viewport. The older rows above it come into view and
 * that row stays on screen near the bottom, however far a tall row was already scrolled into. When that row left the
 * window the list already moved, so it stays where it is.
 */
@Composable
internal fun RevealOlderRows(
    state: LazyListState,
    reveal: OlderPageReveal,
) {
    SideEffect { reveal.listState = state }
    val landing = reveal.landing ?: return
    LaunchedEffect(landing) {
        // The landing composed with its rows, so the next frame's layout already holds them.
        withFrameNanos { }
        val top = state.firstVisibleRow()
        if (top?.key == landing.previousTopKey && top.index > 0) {
            val belowTop = state.layoutInfo.viewportSize.height * OLDER_REVEAL_VIEWPORT_SHARE
            state.animateScrollBy(-(state.firstVisibleItemScrollOffset + belowTop))
        }
        reveal.handled(landing)
    }
}

/**
 * The row at the state's first visible index. Unlike the first entry of `visibleItemsInfo`, it skips a row that shows
 * only inside the list's top content padding, such as the row an Older page just loaded above the top row.
 */
private fun LazyListState.firstVisibleRow(): LazyListItemInfo? {
    val index = firstVisibleItemIndex
    return layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
}

/** How far down the viewport an Older reveal leaves the previous top row's top, keeping that row in view. */
internal const val OLDER_REVEAL_VIEWPORT_SHARE = 0.8f
