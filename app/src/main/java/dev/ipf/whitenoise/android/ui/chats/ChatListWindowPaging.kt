package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.hasFolderWindows
import dev.ipf.whitenoise.android.state.loadEarlierChats
import dev.ipf.whitenoise.android.state.loadMoreChats
import dev.ipf.whitenoise.android.state.loadMoreFolderChats
import dev.ipf.whitenoise.android.state.reportVisibleChat
import dev.ipf.whitenoise.android.state.reportVisibleFolderChat
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Rows from either end of the retained window at which the next MarmotKit page is requested. */
internal const val CHAT_LIST_WINDOW_PREFETCH_ROWS = 10

/** Whether the retained front is close enough to request the rows that precede it. */
internal fun shouldPageChatListBackward(
    firstVisibleIndex: Int,
    hasMoreBefore: Boolean,
    searchActive: Boolean,
    prefetchRows: Int,
): Boolean =
    !searchActive &&
        hasMoreBefore &&
        firstVisibleIndex >= 0 &&
        firstVisibleIndex < prefetchRows

/** Whether the reader is close enough to the retained end to request the rows that follow it. */
internal fun shouldPageChatListForward(
    lastVisibleIndex: Int,
    totalItems: Int,
    prefetchRows: Int,
): Boolean = totalItems > 0 && lastVisibleIndex >= totalItems - prefetchRows

/** Whether the jump-to-top control must remain available for a shifted bounded window. */
internal fun shouldShowChatListJumpToTop(
    firstVisibleIndex: Int,
    hasMoreBefore: Boolean,
    wasVisible: Boolean,
    showIndex: Int,
    hideIndex: Int,
): Boolean =
    when {
        hasMoreBefore -> true
        firstVisibleIndex >= showIndex -> true
        firstVisibleIndex <= hideIndex -> false
        else -> wasVisible
    }

/** The laid-out forward edge: the last visible row's index and the number of rows the list measured. */
internal data class ChatListForwardEdge(
    val lastVisibleIndex: Int,
    val totalItems: Int,
) {
    /**
     * Whether this layout shows the rows a page issued at [paged] brought in: a shifted window moves the
     * retained row the reader was on, and so the last visible index, up the list, and a grown window
     * raises the item count. A layout that only scrolled further down is still the old rows.
     */
    fun consumes(paged: ChatListForwardEdge): Boolean =
        when {
            lastVisibleIndex < paged.lastVisibleIndex -> true
            else -> totalItems > paged.totalItems
        }
}

/**
 * Requests the next forward page whenever the reader is within [prefetchRows] of the retained end,
 * and at most one page ahead of what the lazy list has laid out.
 *
 * Installed rows reach the list a frame or two after the page lands (the controller coalesces its
 * projection rebuild), and during that lag the layout still describes the previous rows. Demand
 * evaluated against that layout, whether because a replacement bumped a revision or because the
 * reader scrolled another row, chains further pages against rows the reader has not reached. At the
 * 200-row cap each chained page shifts the window another 50 rows, and once the first visible key
 * has moved beyond the lazy list's key-retention range the viewport falls back to its old index and
 * skips every row in between. So after [onPageForward] reports an installed page, demand waits for a
 * layout that [ChatListForwardEdge.consumes] it. A page that MDK answers with unchanged rows parks
 * forward demand in the window set, and the settled anchor report completes that page there (#2926).
 */
internal suspend fun collectChatListForwardPaging(
    listState: LazyListState,
    prefetchRows: Int = CHAT_LIST_WINDOW_PREFETCH_ROWS,
    onPageForward: suspend () -> Boolean,
) {
    var unconsumed: ChatListForwardEdge? = null
    snapshotFlow {
        val info = listState.layoutInfo
        ChatListForwardEdge(info.visibleItemsInfo.lastOrNull()?.index ?: -1, info.totalItemsCount)
    }.distinctUntilChanged()
        .collect { edge ->
            unconsumed = unconsumed?.takeUnless(edge::consumes)
            if (unconsumed != null) return@collect
            if (!shouldPageChatListForward(edge.lastVisibleIndex, edge.totalItems, prefetchRows)) return@collect
            if (onPageForward()) unconsumed = edge
        }
}

/**
 * Reports the first settled visible chat row, by item key, so later replacements keep it in place.
 *
 * The list also holds the inline load-error row, the pinned boundary and search headers, so the
 * settled row is resolved by its item key rather than by index: [chatRowKey] returns the key only
 * for a real chat row. Search rows are a filtered projection of the window and are never reported.
 */
internal suspend fun collectChatListVisibleAnchor(
    listState: LazyListState,
    searchActive: () -> Boolean,
    chatRowKey: (Any) -> String?,
    onVisibleAnchor: suspend (String) -> Unit,
) {
    snapshotFlow {
        val settledRowId = listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { chatRowKey(it.key) }
        Triple(listState.isScrollInProgress, searchActive(), settledRowId)
    }.filter { (scrolling, searching, _) -> !scrolling && !searching }
        .map { (_, _, rowId) -> rowId }
        .filterNotNull()
        .distinctUntilChanged()
        .collect { rowId -> onVisibleAnchor(rowId) }
}

/**
 * Whether the chat list's jump-to-top control shows. The screen reads the returned state only where the control is
 * drawn, so a toggle recomposes the control rather than the screen.
 */
@Composable
internal fun rememberChatListJumpToTopVisible(
    chatListState: LazyListState,
    controller: ChatsController,
    viewportOwner: ChatListViewportOwner,
    chatListWindowView: ChatListViewFfi,
    hasEarlierChats: Boolean,
): State<Boolean> {
    // Hysteresis for the jump-to-top button: show once the user is ≥ 5 rows
    // deep, hide only after they climb back to ≤ 2. The 3–4 dead band keeps a
    // quick scroll wiggle near the threshold from toggling the button (issue
    // #413). The previous decision keeps the band sticky.
    // Derived from the viewport, so it resets with the viewport rather than carrying the previous
    // account's depth into a list that now starts at the top.
    val jumpToTopVisibleState = remember(viewportOwner) { mutableStateOf(false) }
    var jumpToTopVisible by jumpToTopVisibleState
    // Observe scroll-index changes in an effect so the whole screen does not
    // subscribe to every LazyColumn index update during a fling.
    LaunchedEffect(chatListState, controller, chatListWindowView, hasEarlierChats) {
        snapshotFlow { chatListState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collect { firstVisibleIndex ->
                jumpToTopVisible =
                    shouldShowChatListJumpToTop(
                        firstVisibleIndex = firstVisibleIndex,
                        hasMoreBefore = hasEarlierChats,
                        wasVisible = jumpToTopVisible,
                        showIndex = CHAT_LIST_JUMP_TO_TOP_SHOW_INDEX,
                        hideIndex = CHAT_LIST_JUMP_TO_TOP_HIDE_INDEX,
                    )
            }
    }
    return jumpToTopVisibleState
}

// MarmotKit 0.10.0 serves the list as a bounded window (50 rows initially, 200 retained).
// Page in either direction near a retained edge, and report the settled visible row so later
// replacements keep it in place instead of resetting to the top.

/** Loads earlier chats as the reader nears the top edge of the retained window. */
@Composable
@NonRestartableComposable
internal fun chatListBackwardPagingEffect(
    chatListState: LazyListState,
    controller: ChatsController,
    chatListWindowView: ChatListViewFfi,
    hasEarlierChats: Boolean,
    searchActive: Boolean,
) {
    val currentSearchActive by rememberUpdatedState(searchActive)
    LaunchedEffect(chatListState, controller, chatListWindowView, hasEarlierChats) {
        snapshotFlow {
            val firstVisibleIndex =
                chatListState.layoutInfo.visibleItemsInfo
                    .firstOrNull()
                    ?.index
                    ?: -1
            firstVisibleIndex to currentSearchActive
        }.distinctUntilChanged()
            .collect { (firstVisibleIndex, searching) ->
                if (
                    shouldPageChatListBackward(
                        firstVisibleIndex = firstVisibleIndex,
                        hasMoreBefore = hasEarlierChats,
                        searchActive = searching,
                        prefetchRows = CHAT_LIST_WINDOW_PREFETCH_ROWS,
                    )
                ) {
                    controller.loadEarlierChats(chatListWindowView)
                }
            }
    }
}

/** Loads later chats near the bottom edge of the retained window and reports the settled visible row. */
@Composable
@NonRestartableComposable
@Suppress("LongParameterList") // One parameter per value the paging effects read, so a stale capture cannot hide.
internal fun chatListForwardPagingEffects(
    chatListState: LazyListState,
    controller: ChatsController,
    chatListWindowView: ChatListViewFfi,
    selectedFolderId: String?,
    advancedFolder: Boolean,
    unreadOnly: Boolean,
    visibleItems: List<ChatListItem>,
    visibleChatIds: Set<String>,
    searchActive: Boolean,
) {
    val currentVisibleItems by rememberUpdatedState(visibleItems)
    val currentVisibleChatIds by rememberUpdatedState(visibleChatIds)
    val currentSearchActive by rememberUpdatedState(searchActive)
    // A rule folder pages its own native windows, so chats beyond the plain windows load as the reader nears the end.
    val folderWindowed = selectedFolderId != null && !unreadOnly && controller.hasFolderWindows()
    LaunchedEffect(chatListState, controller, folderWindowed) {
        if (!folderWindowed) return@LaunchedEffect
        launch { collectChatListForwardPaging(listState = chatListState) { controller.loadMoreFolderChats() } }
        collectChatListVisibleAnchor(
            listState = chatListState,
            searchActive = { currentSearchActive },
            chatRowKey = { key -> (key as? String)?.takeIf(currentVisibleChatIds::contains) },
        ) { rowId ->
            currentVisibleItems.firstOrNull { it.id == rowId }?.group?.let { group ->
                controller.reportVisibleFolderChat(group.groupIdHex)
            }
        }
    }
    LaunchedEffect(chatListState, controller, chatListWindowView, advancedFolder, unreadOnly, folderWindowed) {
        if (advancedFolder || unreadOnly || folderWindowed) return@LaunchedEffect
        collectChatListForwardPaging(listState = chatListState) {
            controller.loadMoreChats(chatListWindowView)
        }
    }
    LaunchedEffect(chatListState, controller, chatListWindowView, advancedFolder, unreadOnly, folderWindowed) {
        if (advancedFolder || unreadOnly || folderWindowed) return@LaunchedEffect
        collectChatListVisibleAnchor(
            listState = chatListState,
            searchActive = { currentSearchActive },
            chatRowKey = { key -> (key as? String)?.takeIf(currentVisibleChatIds::contains) },
        ) { rowId ->
            currentVisibleItems.firstOrNull { it.id == rowId }?.group?.groupIdHex?.let { groupIdHex ->
                controller.reportVisibleChat(groupIdHex, chatListWindowView)
            }
        }
    }
}

// Chat-list jump-to-top FAB thresholds (issue #413). The button shows once the
// first visible row index reaches SHOW, and only hides again once it falls back
// to HIDE — the 3–4 dead band gives hysteresis so a quick scroll wiggle near
// the threshold doesn't flicker the button. SNAP bounds the tap animation: from
// deeper than SNAP rows down we hard-jump to SNAP first, then animate the final
// stretch, so a tap from hundreds of rows deep isn't a multi-second crawl.
private const val CHAT_LIST_JUMP_TO_TOP_SHOW_INDEX = 5

private const val CHAT_LIST_JUMP_TO_TOP_HIDE_INDEX = 2

internal const val CHAT_LIST_JUMP_TO_TOP_SNAP_INDEX = 10
