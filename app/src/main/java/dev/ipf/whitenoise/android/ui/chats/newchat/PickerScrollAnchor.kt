@file:Suppress("MatchingDeclarationName") // Picker viewport and row ordering are one calculation.

package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectedFilter
import java.util.Locale

/** A browse selection moves a keyed row. Apply its neighbor's position only after the new ordering is composed. */
internal class PickerViewport(
    val list: LazyListState,
) {
    internal class Position(
        val index: Int,
        val offset: Int,
    )

    internal var pending by mutableStateOf<Position?>(null)
}

/** A pre-recomposition measure can consume a synchronous scroll request against the old items. */
@Composable
internal fun rememberPickerListState(
    query: String,
    hasPicks: Boolean,
): PickerViewport {
    val list = rememberLazyListState()
    val viewport = remember(list) { PickerViewport(list) }
    val searching = query.isNotBlank()
    val position = viewport.pending
    var wasSearching by remember(list) { mutableStateOf(searching) }
    LaunchedEffect(searching, position) {
        val revealPicks = wasSearching && !searching && hasPicks
        wasSearching = searching
        when {
            revealPicks -> list.scrollToItem(0)
            !searching && position != null -> list.scrollToItem(position.index, position.offset)
        }
        if (viewport.pending === position) viewport.pending = null
    }
    return viewport
}

/** Always reserve the first index so showing the filter cannot shift the entire scrolled list. */
internal fun LazyListScope.pickerSelectionFilter(
    selectedCount: Int,
    showingSelected: Boolean,
    tagPrefix: String,
    onShowSelected: (Boolean) -> Unit,
) {
    item {
        WhiteNoiseSelectedFilter(selectedCount, showingSelected, onShowSelected, tagPrefix = tagPrefix)
    }
}

/** Keep the next visible person at the same offset when the first row moves to or from the pinned picks. */
internal fun PickerViewport.keepPickerNeighborVisible(
    movingKey: String,
    newIndexOf: (String) -> Int,
) {
    // An empty filter has zero height. Compose may report the heading at index one as the first visible item.
    if (!list.canScrollBackward || (list.firstVisibleItemIndex == 1 && list.firstVisibleItemScrollOffset == 0)) {
        pending = PickerViewport.Position(0, 0)
        return
    }
    val visible = list.layoutInfo.visibleItemsInfo
    val first = visible.firstOrNull { it.index == list.firstVisibleItemIndex && it.key == movingKey } ?: return

    for (item in visible) {
        val key = item.key as? String
        if (key == null || item.index <= first.index) continue
        val newIndex = newIndexOf(key)
        if (newIndex >= 0) {
            pending = PickerViewport.Position(newIndex, -item.offset)
            return
        }
    }
    // A very short viewport may have no other visible person to anchor.
    pending = PickerViewport.Position(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
}

/** Index including the filter and any Selected and Contacts headings in the unfiltered contact picker. */
internal fun contactBrowseIndex(
    accountHex: String,
    picks: List<RecipientSearch.Candidate>,
    directory: List<RecipientSearch.Candidate>,
): Int {
    val selectedHexes = picks.mapTo(HashSet(picks.size)) { it.accountIdHex.lowercase(Locale.ROOT) }
    val remaining = directory.withoutPickedMembers(selectedHexes)
    val pickedIndex = picks.indexOfFirst { it.accountIdHex == accountHex }
    val selectedHeadingRows = if (picks.isNotEmpty() && remaining.isNotEmpty()) 1 else 0
    val firstPickIndex = 1 + selectedHeadingRows
    if (pickedIndex >= 0) return firstPickIndex + pickedIndex
    val remainingIndex = remaining.indexOfFirst { it.accountIdHex == accountHex }
    val contactHeadingIndex = firstPickIndex + picks.size
    return if (remainingIndex < 0) -1 else contactHeadingIndex + 1 + remainingIndex
}

/** A selected contact already has a keyed row above the directory. */
internal fun List<RecipientSearch.Candidate>.withoutPickedMembers(selectedHexes: Set<String>) =
    filterNot { it.accountIdHex.lowercase(Locale.ROOT) in selectedHexes }

/** Newest first for display. Share user keeps the caller's selection order for sending. */
internal fun List<RecipientSearch.Candidate>.displayPicked(addMembers: Boolean) = if (addMembers) this else asReversed()

/** Returns the staged rows that the current picker can still confirm. */
internal fun eligibleContactSelection(
    selected: List<RecipientSearch.Candidate>,
    excludedIds: Set<String>,
): List<RecipientSearch.Candidate> =
    if (excludedIds.isEmpty()) {
        selected.toList()
    } else {
        selected.filter { member -> excludedIds.none { it.equals(member.accountIdHex, ignoreCase = true) } }
    }
