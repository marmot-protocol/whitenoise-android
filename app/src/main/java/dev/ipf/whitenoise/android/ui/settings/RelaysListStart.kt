package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember

/**
 * Relays' list state, kept at the top until the reader scrolls. Invitation delivery and the callouts lead the list
 * but arrive after its first frame, and a lazy list keeps its first visible item in place when items are added
 * before it, which would open Relays with its warnings above the viewport. When the screen opened at its start,
 * whenever [leading] changes while the list still rests there, the start is asked for again before the next measure,
 * so the new items show. A list the reader has scrolled, or is scrolling, stays where it is.
 *
 * Whether the screen opened at its start is decided once, on first composition: a restored scroll position or a
 * pending settings search reveal means it did not. Lists and health load again on return, and that short first frame
 * clamps a restored position to the start, so checking the position alone would send that reader back to the top.
 */
@Composable
internal fun rememberRelaysListState(vararg leading: Any?): LazyListState {
    val state = rememberLazyListState()
    val revealPending = LocalSettingsSearchTarget.current != null && !LocalSettingsSearchRevealConsumed.current
    val openedAtStart =
        remember { !revealPending && state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0 }
    DisposableEffect(*leading) {
        // Effects run before this frame's measure, so the state still describes the viewport the reader last saw.
        val atStart = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
        if (openedAtStart && atStart && !state.isScrollInProgress) state.requestScrollToItem(0)
        onDispose {}
    }
    return state
}
