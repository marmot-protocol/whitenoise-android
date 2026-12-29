@file:Suppress("MatchingDeclarationName") // Picker viewport and row ordering are one calculation.

package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.lazy.LazyListState
import dev.ipf.whitenoise.android.core.RecipientSearch
import java.util.Locale

/** Keep the next visible person at the same offset when the first row moves to or from the pinned picks. */
internal fun LazyListState.keepPickerNeighborVisible(
    movingKey: String,
    newIndexOf: (String) -> Int,
) {
    val visible = layoutInfo.visibleItemsInfo
    val first = visible.firstOrNull { it.index == firstVisibleItemIndex } ?: return
    if (first.key != movingKey) return

    for (item in visible) {
        val key = item.key as? String
        if (key == null || item.index <= first.index) continue
        val newIndex = newIndexOf(key)
        if (newIndex >= 0) {
            requestScrollToItem(newIndex, -item.offset)
            return
        }
    }
    // A very short viewport may have no other visible person to anchor.
    requestScrollToItem(firstVisibleItemIndex, firstVisibleItemScrollOffset)
}

/** Index after the Selected and Contacts headings in the unfiltered contact picker. */
internal fun contactBrowseIndex(
    accountHex: String,
    picks: List<RecipientSearch.Candidate>,
    directory: List<RecipientSearch.Candidate>,
): Int {
    val selectedHexes = picks.mapTo(HashSet(picks.size)) { it.accountIdHex.lowercase(Locale.ROOT) }
    val remaining = directory.withoutPickedMembers(selectedHexes)
    val pickedIndex = picks.indexOfFirst { it.accountIdHex == accountHex }
    val selectedHeadingRows = if (picks.isNotEmpty() && remaining.isNotEmpty()) 1 else 0
    if (pickedIndex >= 0) return selectedHeadingRows + pickedIndex
    val remainingIndex = remaining.indexOfFirst { it.accountIdHex == accountHex }
    val contactHeadingIndex = selectedHeadingRows + picks.size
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
