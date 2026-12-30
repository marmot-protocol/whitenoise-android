package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver

/** The rows a settings list starts with: [items] adds one for each of [keys], in that order. */
internal class AgentRows(
    val keys: List<String> = emptyList(),
    val items: LazyListScope.() -> Unit = {},
)

/** The row at the top of a list by its [key], if it has one, and how far that row is scrolled out. */
internal class ListRow(
    val key: String? = null,
    val offset: Int = 0,
) {
    companion object {
        /** Saves what [current] returns for the restored row, asked at the moment of saving. */
        fun saver(current: (ListRow) -> ListRow): Saver<ListRow, Any> =
            listSaver<ListRow, Any?>(
                save = { restored -> current(restored).let { listOf(it.key, it.offset) } },
                restore = { (key, offset) -> ListRow(key as String?, offset as Int) },
            )
    }
}

/** The row this list shows at its top. */
internal fun LazyListState.topRow(): ListRow {
    val row = layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstVisibleItemIndex }
    return ListRow(row?.key as? String, firstVisibleItemScrollOffset)
}
