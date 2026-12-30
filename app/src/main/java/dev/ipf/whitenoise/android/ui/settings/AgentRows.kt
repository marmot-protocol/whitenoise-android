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

/**
 * The row at the top of a list that starts with agents, and how far that row is scrolled out. It is known by its [key],
 * or [below] the agents by its place there. A list at its very top has neither.
 */
internal class ListRow(
    val key: String? = null,
    val offset: Int = 0,
    val below: Int? = null,
) {
    companion object {
        /** Saves what [current] returns for the restored row, asked at the moment of saving. */
        fun saver(current: (ListRow) -> ListRow): Saver<ListRow, Any> =
            listSaver<ListRow, Any?>(
                save = { restored -> current(restored).let { listOf(it.key, it.offset, it.below) } },
                restore = { (key, offset, below) -> ListRow(key as String?, offset as Int, below as Int?) },
            )
    }
}

/** The row this list shows at its top, below [agents] or one of them. */
internal fun LazyListState.topRow(agents: List<String>): ListRow {
    val place = firstVisibleItemIndex
    val offset = firstVisibleItemScrollOffset
    if (place == 0 && offset == 0) return ListRow()
    val key = layoutInfo.visibleItemsInfo.firstOrNull { it.index == place }?.key as? String
    return ListRow(key, offset, (place - agents.size).takeIf { it >= 0 && key !in agents })
}
