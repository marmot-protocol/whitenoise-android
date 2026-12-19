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
    trackHeaderPosition(
        state = state,
        itemCount = { state.layoutInfo.totalItemsCount },
        firstIndex = { state.firstVisibleItemIndex },
        firstOffset = { state.firstVisibleItemScrollOffset },
    )

/** Use the same pinned header for a grid restored partway through its content. */
internal fun Modifier.trackWhiteNoiseHeader(state: LazyGridState): Modifier =
    trackHeaderPosition(
        state = state,
        itemCount = { state.layoutInfo.totalItemsCount },
        firstIndex = { state.firstVisibleItemIndex },
        firstOffset = { state.firstVisibleItemScrollOffset },
    )

/** Read the current offset limit inside the snapshot so layout changes also update a stationary header. */
@OptIn(ExperimentalMaterial3Api::class)
private fun Modifier.trackHeaderPosition(
    state: Any,
    itemCount: () -> Int,
    firstIndex: () -> Int,
    firstOffset: () -> Int,
): Modifier =
    composed {
        val behavior = LocalWhiteNoiseHeaderScroll.current
        DisposableEffect(behavior) { onDispose { behavior?.state?.contentOffset = 0f } }
        LaunchedEffect(state, behavior) {
            if (behavior == null) return@LaunchedEffect
            var correctionSeq = 0
            // Re-pin on every observed mismatch without tuple allocations; sequence bits stop dedupe on repeat drifts.
            snapshotFlow {
                val target =
                    when {
                        itemCount() == 0 -> 0f
                        firstIndex() > 0 -> behavior.state.heightOffsetLimit
                        else -> -firstOffset().toFloat()
                    }
                if (behavior.state.contentOffset == target) {
                    Long.MIN_VALUE
                } else {
                    correctionSeq = (correctionSeq and HEADER_SEQ_MASK) + 1
                    (target.toRawBits().toLong() shl HEADER_OFFSET_SHIFT) or correctionSeq.toLong()
                }
            }.collect { packed ->
                if (packed != Long.MIN_VALUE) {
                    behavior.state.contentOffset = Float.fromBits((packed ushr HEADER_OFFSET_SHIFT).toInt())
                }
            }
        }
        this
    }

private const val HEADER_OFFSET_SHIFT = 32
private const val HEADER_SEQ_MASK = 0x3FFF_FFFF
