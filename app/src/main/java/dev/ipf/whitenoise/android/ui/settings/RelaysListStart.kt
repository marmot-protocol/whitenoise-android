package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayListsFfi

/**
 * Relays' list state, kept at the top until the reader scrolls. Invitation delivery and the callouts lead the list
 * but arrive after its first frame, and a lazy list keeps its first visible item in place when items are added
 * before it, which would open Relays with its warnings above the viewport. When the screen opened at its start,
 * whenever [leading] changes while the list still rests there, the start is asked for again before the next measure,
 * so the new items show. A list the reader has scrolled, or is scrolling, stays where it is.
 *
 * Whether the screen opened at its start is decided once, on first composition: a restored scroll position or a
 * pending settings search reveal of an item or row means it did not. Lists and health load again on return, and
 * that short first frame clamps a restored position to the start, so checking the position alone would send that
 * reader back to the top.
 */
@Composable
internal fun rememberRelaysListState(vararg leading: Any?): LazyListState {
    val state = rememberLazyListState()
    // Only a target naming an item or a row is revealed, and only such a reveal moves the list; one naming just the
    // page, as the search result for Relays itself does, opens it at its start.
    val target = LocalSettingsSearchTarget.current
    val revealPending =
        target != null &&
            (target.itemKey != null || target.rowKey != null) &&
            !LocalSettingsSearchRevealConsumed.current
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

/** True once initial relay lists and health have settled enough for a one-shot Settings Search reveal. */
internal fun isRelaysSearchRevealReady(
    lists: AccountRelayListsFfi?,
    refresh: RelayListRefresh,
    relayHealth: AccountRelayHealthState?,
): Boolean {
    val listsSettled = lists != null || refresh == RelayListRefresh.Failed
    val healthSettled = relayHealth == null || relayHealth.health != null || relayHealth.initialReadSettled
    return listsSettled && healthSettled
}

/** Publication status rows for Profile relays and Inbox relays plus manual list refresh. */
internal fun LazyListScope.relayListsContent(
    state: RelaysUiState,
    lists: AccountRelayListsFfi?,
    onRefresh: () -> Unit,
) {
    item(key = "search.Relays.3") {
        SettingsGroup(modifier = Modifier.testTag("relay.publication.group")) {
            relayPublicationRows(state, onRefresh)
        }
    }
    item(key = "search.Relays.4") { SettingsExplainer(stringResource(relayListsHelpRes(lists))) }
}
