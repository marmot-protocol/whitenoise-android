package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * Relays' list state, kept at the top until the reader scrolls. Invitation delivery and the callouts lead the list
 * but arrive after its first frame, and a lazy list keeps its first visible item in place when items are added
 * before it, which would open Relays with its warnings above the viewport. Whenever [leading] changes while the list
 * rests at its start, the start is asked for again before the next measure, so the new items show. A list the reader
 * has scrolled, or is scrolling, stays where it is.
 */
@Composable
internal fun rememberRelaysListState(vararg leading: Any?): LazyListState {
    val state = rememberLazyListState()
    DisposableEffect(*leading) {
        // Effects run before this frame's measure, so the state still describes the viewport the reader last saw.
        val atStart = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
        if (atStart && !state.isScrollInProgress) state.requestScrollToItem(0)
        onDispose {}
    }
    return state
}
