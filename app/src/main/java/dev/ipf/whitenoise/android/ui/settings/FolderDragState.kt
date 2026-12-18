package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt

/** A drag previews movement locally; only dropping a surviving folder commits a reorder. */
internal class FolderDragState(
    private val list: LazyListState,
    private val ids: () -> List<String>,
) {
    var folderId: String? by mutableStateOf(null)
        private set
    private var center by mutableFloatStateOf(0f)
    private var height = 0
    private var pinned: PinnableContainer.PinnedHandle? = null
    private var sourceIds = emptyList<String>()
    private var expectedIds = emptyList<String>()
    val placements = FolderDragPlacements(list)
    private var releasePositions = emptyMap<String, Float>()
    private var restoreViewport: (() -> Unit)? = null
    private var releaseFraction by mutableFloatStateOf(0f)
    var releasing by mutableStateOf(false)
        private set
    var releaseGeneration by mutableIntStateOf(0)
        private set
    val targetId by derivedStateOf { target(ids()) }

    /** Starts from the list's measured slot and pins the held row through release, even if an offscreen save fails. */
    fun start(
        id: String,
        pinnable: PinnableContainer? = null,
    ) {
        if (folderId != null) return
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        pinned = pinnable?.pin()
        releaseGeneration++
        sourceIds = ids().toList()
        center = item.offset + item.size / 2f
        height = item.size
        folderId = id
    }

    /** Pointer deltas stay in viewport coordinates while each row reports its actual lazy-list placement. */
    fun drag(distance: Float) {
        if (releasing) return
        center += distance
    }

    /** Ownership/order invalidation retires every transient coordinate without writing the store. */
    fun cancel() {
        folderId = null
        releasing = false
        releasePositions = emptyMap()
        restoreViewport = null
        placements.clearTranslations()
        pinned?.release()
        pinned = null
    }

    /** The dragged row follows the finger; siblings leave a measured insertion-sized gap. */
    fun translation(id: String): Float =
        when {
            folderId == null -> 0f
            releasing -> releaseTranslation(id)
            id == folderId -> center - (placements.top(id) ?: center - height / 2f) - height / 2f
            else -> siblingTranslation(id)
        }

    /** A surviving measured row settles from the captured release frame to its authoritative position. */
    private fun releaseTranslation(id: String): Float {
        val position = releasePositions[id]
        val placedTop = placements.top(id)
        return if (position != null && placedTop != null) (position - placedTop) * (1f - releaseFraction) else 0f
    }

    /** Only siblings between the source and insertion target move by the grabbed row's measured footprint. */
    private fun siblingTranslation(id: String): Float {
        val current = ids()
        val from = current.indexOf(folderId)
        val to = current.indexOf(targetId)
        val index = current.indexOf(id)
        val displacement = (height + list.layoutInfo.mainAxisItemSpacing).toFloat()
        return when {
            from < to && index > from && index <= to -> -displacement
            to >= 0 && to < from && index >= to && index < from -> displacement
            else -> 0f
        }
    }

    /** Original layout slots remain stable while sibling draw offsets animate around the gap. */
    fun target(ids: List<String>): String? {
        if (folderId == null) return null
        return list.layoutInfo.visibleItemsInfo
            .filter { it.key in ids }
            .minByOrNull { kotlin.math.abs(center - it.offset - it.size / 2f) }
            ?.key as? String
    }

    /** Commits the previewed insertion once, retaining the visible frame until the store responds. */
    fun drop(
        ids: List<String>,
        onMove: (String, Int) -> Unit,
    ) {
        val id = folderId ?: return
        val from = ids.indexOf(id)
        val to = ids.indexOf(target(ids))
        val missingEndpoint = from < 0 || to < 0
        if (releasing || ids != sourceIds || missingEndpoint) return cancel()
        releasePositions = placements.capture(ids)
        expectedIds = ids.toMutableList().apply { add(to, removeAt(from)) }
        releaseFraction = 0f
        releasing = true
        releaseGeneration++
        if (from != to) {
            // Following the first visible key would pull the list along with the reorder.
            // A downward insertion shares the old target's bottom, an upward one its top.
            if (list.firstVisibleItemIndex in minOf(from, to)..maxOf(from, to)) {
                val slot = list.layoutInfo.visibleItemsInfo.first { it.key == ids[to] }
                val top = if (from < to) slot.offset + slot.size - height else slot.offset
                val index = slot.index
                restoreViewport = { list.requestScrollToItem(index, -top) }
            }
            onMove(id, to - from)
        }
    }

    /** Accept only our saved reorder; an external mutation cannot inherit stale drag coordinates. */
    fun orderChanged(current: List<String>) {
        if (folderId == null || current == sourceIds) return
        if (releasing && current == expectedIds) {
            restoreViewport?.invoke()
            restoreViewport = null
        } else {
            cancel()
        }
    }

    /**
     * Reads the authoritative layout after the synchronous store callback. A rejected save leaves
     * the old order in place and animates back there, without claiming the preview was persisted.
     */
    suspend fun settle(enabled: Boolean) {
        if (!releasing) return
        val generation = releaseGeneration
        withFrameNanos { }
        if (!releasing) return
        Animatable(0f).animateTo(1f, if (enabled) tween(RELEASE_MILLIS) else snap()) {
            if (generation == releaseGeneration) releaseFraction = value
        }
        if (generation == releaseGeneration) cancel()
    }

    /** Auto-scroll direction (-1 up, +1 down, 0 parked); release never keeps scrolling the list. */
    fun edgeScrollDirection(edge: Float): Int {
        if (folderId == null || releasing) return 0
        val info = list.layoutInfo
        return when {
            center < info.viewportStartOffset + edge && list.canScrollBackward -> -1
            center > info.viewportEndOffset - edge && list.canScrollForward -> 1
            else -> 0
        }
    }

    private companion object {
        const val RELEASE_MILLIS = 180
    }
}

private val EDGE_SCROLL_ZONE = 48.dp
private val EDGE_SCROLL_SPEED = 480.dp
private const val MAX_EDGE_SCROLL_DT_SECONDS = 0.05f
private const val NANOS_PER_SECOND = 1_000_000_000f

/** Density- and frame-rate-independent scroll distance for one edge auto-scroll frame. */
internal fun folderEdgeScrollStep(
    direction: Int,
    speedPxPerSecond: Float,
    dtSeconds: Float,
): Float = direction * speedPxPerSecond * dtSeconds.coerceIn(0f, MAX_EDGE_SCROLL_DT_SECONDS)

/** Stop stale gestures if folders change; edge scrolling reaches folders outside the first viewport. */
@Composable
internal fun rememberFolderDrag(
    list: LazyListState,
    ids: List<String>,
): FolderDragState {
    val latestIds by rememberUpdatedState(ids)
    val drag = remember(list) { FolderDragState(list) { latestIds } }
    val density = LocalDensity.current
    val edge = with(density) { EDGE_SCROLL_ZONE.toPx() }
    val speedPxPerSecond = with(density) { EDGE_SCROLL_SPEED.toPx() }
    val enabled = rememberSystemAnimationsEnabled()
    SideEffect { drag.orderChanged(ids) }
    LaunchedEffect(drag.releaseGeneration, enabled) { drag.settle(enabled) }
    LaunchedEffect(drag, edge, speedPxPerSecond) {
        snapshotFlow { drag.edgeScrollDirection(edge) }
            .distinctUntilChanged()
            .collectLatest { direction ->
                if (direction == 0) return@collectLatest
                var lastNanos = withFrameNanos { it }
                while (drag.edgeScrollDirection(edge) == direction) {
                    val now = withFrameNanos { it }
                    val dt = (now - lastNanos) / NANOS_PER_SECOND
                    lastNanos = now
                    val step = folderEdgeScrollStep(direction, speedPxPerSecond, dt)
                    if (step != 0f && list.scrollBy(step) == 0f) break
                }
            }
    }
    return drag
}

/** Keep callbacks fresh without restarting the pointer coroutine during an active drag. */
@Composable
internal fun Modifier.folderDragHandle(
    id: String,
    drag: FolderDragState,
    ids: List<String>,
    onMove: (String, Int) -> Unit,
): Modifier {
    val latestIds by rememberUpdatedState(ids)
    val latestMove by rememberUpdatedState(onMove)
    val pinnable = LocalPinnableContainer.current
    return pointerInput(id, drag) {
        try {
            detectDragGestures(
                onDragStart = { drag.start(id, pinnable) },
                onDragEnd = { if (drag.folderId == id) drag.drop(latestIds, latestMove) },
                onDragCancel = { if (drag.folderId == id) drag.cancel() },
            ) { change, amount ->
                change.consume()
                if (drag.folderId == id) drag.drag(amount.y)
            }
        } finally {
            if (drag.folderId == id) drag.cancel()
        }
    }
}

/** Siblings animate around an insertion gap; the grabbed row and release frame remain exact. */
@Composable
internal fun folderDragRowModifier(
    id: String,
    drag: FolderDragState,
): Modifier {
    val enabled = rememberSystemAnimationsEnabled()
    val moving = drag.folderId == id
    val siblingOffset by
        animateFloatAsState(
            targetValue = if (moving || drag.releasing) 0f else drag.translation(id),
            animationSpec = if (enabled) tween(120) else snap(),
            label = "folder insertion gap",
        )
    DisposableEffect(id, drag) { onDispose { drag.placements.forget(id) } }
    return Modifier
        .zIndex(if (moving) 1f else 0f)
        .onPlaced { drag.placements.record(id, it.positionInWindow().y) }
        .offset {
            val translation = if (moving || drag.releasing) drag.translation(id) else siblingOffset
            drag.placements.recordTranslation(id, translation)
            IntOffset(0, translation.roundToInt())
        }
}
