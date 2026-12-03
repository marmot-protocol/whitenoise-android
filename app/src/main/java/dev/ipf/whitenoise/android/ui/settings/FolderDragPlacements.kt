package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue

/**
 * Actual pre-offset lazy-row positions in the list's item-offset space. Pinned offscreen rows
 * collapse uncomposed slots, so neither total consumed scroll nor visibleItemsInfo locates them.
 *
 * Rows report window positions, and any row the list reports as visible calibrates the origin.
 * A row can therefore sit inside any number of wrapper layouts without shifting the drop target.
 */
internal class FolderDragPlacements(
    private val list: LazyListState,
) {
    private val windowTops = mutableStateMapOf<String, Float>()
    private var origin by mutableFloatStateOf(Float.NaN)
    private val translations = mutableMapOf<String, Float>()

    /** Reads a currently placed row, including a pinned row outside visibleItemsInfo. */
    fun top(id: String): Float? {
        val top = windowTops[id] ?: return null
        return if (origin.isNaN()) null else top - origin
    }

    /**
     * Records a row's pre-offset window position. A visible row pairs it with the offset the list
     * measured in the same pass, which locates the origin used by target and edge scrolling.
     */
    fun record(
        id: String,
        windowTop: Float,
    ) {
        windowTops[id] = windowTop
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        origin = windowTop - item.offset
    }

    /** Captures the drawn displacement, including a sibling animation interrupted between its endpoints. */
    fun recordTranslation(
        id: String,
        translation: Float,
    ) {
        translations[id] = translation
    }

    /** Disposed lazy rows cannot contribute stale coordinates to a later release. */
    fun forget(id: String) {
        windowTops.remove(id)
        translations.remove(id)
    }

    /** Records every surviving placed row's rendered position before authoritative reordering changes its slot. */
    fun capture(ids: List<String>): Map<String, Float> =
        ids
            .mapNotNull { id -> top(id)?.let { id to it + (translations[id] ?: 0f) } }
            .toMap()

    /** A finished drag retains current row placement but retires its transient displacement history. */
    fun clearTranslations() {
        translations.clear()
    }
}
