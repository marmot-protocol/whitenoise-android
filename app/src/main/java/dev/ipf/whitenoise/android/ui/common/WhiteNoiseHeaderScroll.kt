package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed

/** Track restored and programmatic positions as well as native nested scrolling. */
fun Modifier.trackWhiteNoiseHeader(state: LazyListState): Modifier =
    trackHeaderPosition(state) {
        Triple(state.layoutInfo.totalItemsCount, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
    }

/** Use the same pinned header for a grid restored partway through its content. */
internal fun Modifier.trackWhiteNoiseHeader(state: LazyGridState): Modifier =
    trackHeaderPosition(state) {
        Triple(state.layoutInfo.totalItemsCount, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
    }

/** Read the current offset limit inside the snapshot so layout changes also update a stationary header. */
@OptIn(ExperimentalMaterial3Api::class)
private fun Modifier.trackHeaderPosition(
    state: Any,
    position: () -> Triple<Int, Int, Int>,
): Modifier =
    composed {
        val behavior = LocalWhiteNoiseHeaderScroll.current
        DisposableEffect(behavior) { onDispose { behavior?.state?.contentOffset = 0f } }
        LaunchedEffect(state, behavior) {
            if (behavior == null) return@LaunchedEffect
            snapshotFlow { position() to behavior.state.heightOffsetLimit }.collect { (current, heightOffsetLimit) ->
                val (count, index, offset) = current
                behavior.state.contentOffset =
                    when {
                        count == 0 -> 0f
                        index > 0 -> heightOffsetLimit
                        else -> -offset.toFloat()
                    }
            }
        }
        this
    }
