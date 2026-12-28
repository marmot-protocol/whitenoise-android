package dev.ipf.whitenoise.android.ui.share

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ChatFolder
import java.util.Locale

/** Transient picker browsing state; it never writes recipient selection or home-screen preferences. */
@Stable
internal class DestinationFolderFilterState {
    var folderId by mutableStateOf<String?>(null)
        private set
    var reviewingSelected by mutableStateOf(false)
        private set
    var reviewRequestCount by mutableIntStateOf(0)
        private set

    /** Selects one browsing filter without changing any recipients. */
    fun selectFolder(id: String?) {
        folderId = id
        reviewingSelected = false
    }

    /** Reveals the complete explicit selection, including recipients hidden by a previous filter. */
    fun reviewSelected() {
        folderId = null
        reviewingSelected = true
        reviewRequestCount++
    }

    /**
     * Resolves the normalized ID allow-list once for the current filter mode so callers can filter
     * destinations in O(T) via O(1) hash lookups instead of O(T^2) per-item linear scans.
     * Returns `null` when all destinations are eligible.
     */
    fun allowedIds(
        rows: List<Pair<ChatFolder, List<String>>>,
        selected: List<String>,
    ): Set<String>? =
        when {
            reviewingSelected && selected.isNotEmpty() ->
                selected.mapTo(HashSet(selected.size)) { it.lowercase(Locale.ROOT) }
            folderId != null ->
                rows.firstOrNull { it.first.id == folderId }?.second?.let { ids ->
                    ids.mapTo(HashSet(ids.size)) { it.lowercase(Locale.ROOT) }
                }
            else -> null
        }

    /** Filters [items] in O(T) using a single precomputed [HashSet] for the active folder or selection. */
    inline fun <T> filterTargets(
        items: List<T>,
        rows: List<Pair<ChatFolder, List<String>>>,
        selected: List<String>,
        idOf: (T) -> String,
    ): List<T> {
        val allowed = allowedIds(rows, selected) ?: return items
        return items.filter { idOf(it).lowercase(Locale.ROOT) in allowed }
    }

    /** Intersects the existing search results with eligible folder membership or the selected-only view. */
    fun accepts(
        id: String,
        rows: List<Pair<ChatFolder, List<String>>>,
        selected: List<String>,
    ): Boolean {
        val normalized = id.lowercase(Locale.ROOT)
        return when {
            reviewingSelected && selected.isNotEmpty() -> normalized in selected
            folderId != null -> rows.firstOrNull { it.first.id == folderId }?.second?.contains(normalized) ?: true
            else -> true
        }
    }
}

/** Bundled destination-picker folder rows and whether every rule input for the active filter is complete. */
internal data class DestinationFolderBundle(
    val rows: List<Pair<ChatFolder, List<String>>>,
    val complete: Boolean,
)

/** A commit may use only the explicit selection shown by the current list filter and search. */
internal fun selectedDestinationsHidden(
    selected: List<String>,
    displayedIds: List<String>,
): Boolean {
    if (selected.isEmpty()) return false
    val displayed = displayedIds.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) }
    return selected.any { it.lowercase(Locale.ROOT) !in displayed }
}
