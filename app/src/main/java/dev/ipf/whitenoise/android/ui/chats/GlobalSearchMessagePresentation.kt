package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** The rendered message results and their one-time return-focus modifier. */
internal class GlobalSearchMessagePresentation(
    val content: GlobalSearchResultsContent,
    val returnFocus: @Composable (GlobalSearchResult) -> Modifier,
)

/** Prepares the message rows and gives an already-visible return target one focus attempt. */
@Composable
internal fun globalSearchMessagePresentation(
    appState: WhiteNoiseAppState,
    state: GlobalSearchResultsState?,
    chats: List<ChatListItem>,
    titleCopy: GroupTitleCopy,
    filterCount: Int,
    actions: GlobalSearchResultsActions,
    owner: GlobalSearchSelectionOwner?,
    listState: LazyListState,
    selectionMode: Boolean,
    returnPending: Boolean,
): GlobalSearchMessagePresentation {
    val returnedSelection = rememberReturnedSearchSelection(owner)

    /** Checks whether the row already occupies a stable position in the viewport. */
    fun visible(result: GlobalSearchResult): Boolean =
        !listState.isScrollInProgress &&
            listState.layoutInfo.visibleItemsInfo.any { it.key == globalSearchResultItemKey(result) }

    globalSearchReturnFocusExpiryEffect(owner, !returnPending && state?.failed != true) {
        val selected = returnedSelection?.takeIf { it == owner?.selected }
        val result = state?.results?.firstOrNull { selected?.matches(it.groupIdHex, it.messageIdHex) == true }
        !selectionMode && result != null && visible(result)
    }
    val selected =
        remember(owner, returnedSelection, owner?.selected) {
            { result: GlobalSearchResult ->
                returnedSelection == owner?.selected &&
                    returnedSelection?.matches(result.groupIdHex, result.messageIdHex) == true
            }
        }
    val content = globalSearchResultsContent(appState, state, chats, titleCopy, filterCount, selected, actions)
    return GlobalSearchMessagePresentation(content) { result ->
        globalSearchReturnFocusModifier(
            restoredSelection = !selectionMode && content.selected(result),
            returnGeneration = owner?.returnGeneration ?: 0L,
            consumeReturn = { owner?.let { it.consumeReturnFocus(it.returnGeneration) } == true },
        ) { visible(result) }
    }
}
