package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.TimelineMessage
import kotlinx.coroutines.withTimeoutOrNull

private const val TIMELINE_JUMP_LAYOUT_TIMEOUT_MILLIS = 750L

/** Waits for new rows to measure before a jump uses their indices. A measured timeline returns immediately. */
internal suspend fun ConversationTimelineViewport.awaitTimelineLayout(timeline: () -> List<TimelineMessage>): Boolean {
    if (hasMeasuredTimeline(timeline())) return true
    return withTimeoutOrNull(TIMELINE_JUMP_LAYOUT_TIMEOUT_MILLIS) {
        awaitTimelineLayoutWhile(timeline) { true }
    } ?: false
}

/** Waits for the current publication until the caller's row or navigation intent is gone. */
internal suspend fun ConversationTimelineViewport.awaitTimelineLayoutWhile(
    timeline: () -> List<TimelineMessage>,
    stillWanted: () -> Boolean,
): Boolean {
    while (!hasMeasuredTimeline(timeline())) {
        if (!stillWanted()) return false
        withFrameNanos { }
    }
    return stillWanted()
}

/** Checks the reversed row's content against the reading viewport, excluding its decorative sender gap. */
internal fun LazyListLayoutInfo.isItemFullyVisible(
    index: Int,
    leadingSenderGapPx: (Any) -> Int,
): Boolean {
    val item = visibleItemsInfo.firstOrNull { it.index == index } ?: return false
    val contentSize = item.size - leadingSenderGapPx(item.key).coerceIn(0, item.size)
    return item.offset >= viewportStartOffset && item.offset + contentSize <= viewportEndOffset
}

/** Separates the one native list's paint area from the measured foreground composer's reading occlusion. */
@Stable
internal class ConversationTimelineViewport(
    private val listState: LazyListState,
) {
    private var measuredTimelinePublication by mutableStateOf<List<TimelineMessage>?>(null, referentialEqualityPolicy())
    private var measuredTrailingRowCount by mutableIntStateOf(0)
    private var measuredNativeLayout: LazyListLayoutInfo? = null
    val senderGapMeasurements = ConversationSenderGapMeasurements()

    /** Whether a drag, fling or programmatic scroll is still moving the transcript. */
    val scrollInProgress: Boolean get() = listState.isScrollInProgress

    /** Whether the layout has measured this publication and, when supplied, its rows below the messages. */
    fun hasMeasuredTimeline(
        publication: List<TimelineMessage>,
        trailingRowCount: Int? = null,
    ): Boolean =
        measuredTimelinePublication === publication &&
            (trailingRowCount == null || measuredTrailingRowCount == trailingRowCount)

    /** Acknowledges the immutable publication captured by the completed native list measure. */
    fun onTimelineMeasured(
        publication: List<TimelineMessage>,
        trailingRowCount: Int = 0,
    ) {
        // Capture the completed native object without subscribing this outer measure to its publication.
        measuredNativeLayout = Snapshot.withoutReadObservation { listState.layoutInfo }
        measuredTrailingRowCount = trailingRowCount
        measuredTimelinePublication = publication
    }

    var enabled by mutableStateOf(false)
    private var measuredPadding by mutableStateOf(0 to 0)
    var foregroundHeightPx by mutableIntStateOf(0)
        private set
    var compactHeightPx by mutableIntStateOf(0)
        private set
    private var chromeHeightPx by mutableIntStateOf(0)
    private var paintBoundsInWindow by mutableStateOf<Rect?>(null)

    /** Records the actual shared surface interval independently of custom panels and keyboard insets. */
    fun onComposerMeasured(
        foregroundHeightPx: Int,
        compactHeightPx: Int,
    ) {
        this.foregroundHeightPx = foregroundHeightPx.coerceAtLeast(0)
        if (compactHeightPx > 0) this.compactHeightPx = compactHeightPx
    }

    /** Includes keyboard/custom panel clearance, permitting overlap only within the measured foreground. */
    fun onBottomChromeMeasured(heightPx: Int) {
        chromeHeightPx = heightPx.coerceAtLeast(0)
    }

    /** Computes paint extension; the remaining Scaffold padding continues to exclude keyboard/custom panels. */
    fun overlayPadding(
        density: Density,
        enabled: Boolean = this.enabled,
    ): Dp =
        with(density) {
            (if (enabled) foregroundHeightPx.coerceAtMost(chromeHeightPx) else 0).toDp()
        }

    /**
     * Only overlap present in this native layout pass is removed, avoiding
     * mixed-frame measurement projections. The transcript is reversed, so the
     * composer's clearance is the list's before-content padding.
     */
    fun readingLayoutInfo(): LazyListLayoutInfo {
        val native = listState.layoutInfo
        val (base, overlap) = measuredPadding
        val laidOutOverlap = (native.beforeContentPadding - base).coerceIn(0, overlap)
        return conversationReadingLayoutInfo(native, laidOutOverlap)
    }

    /** Commits padding only after the corresponding native list measure has completed. */
    fun onPaddingMeasured(
        basePx: Int,
        overlapPx: Int,
    ) {
        measuredPadding = basePx.coerceAtLeast(0) to overlapPx.coerceAtLeast(0)
    }

    /** Projects only padding consumed by the same completed native measure as this accepted row. */
    fun composerSendProjection(
        publication: List<TimelineMessage>,
        presentationId: String?,
    ): ComposerSendViewportProjection? {
        val native = listState.layoutInfo
        val sameMeasure = enabled && hasMeasuredTimeline(publication) && native === measuredNativeLayout
        val acceptedRow =
            presentationId == null ||
                publication.lastOrNull()?.presentationId == presentationId ||
                publication.any { it.presentationId == presentationId }
        val (base, measuredOverlap) = measuredPadding
        val consumed = native.beforeContentPadding - base
        val validOverlap = consumed in 0..measuredOverlap
        return paintBoundsInWindow?.takeIf { sameMeasure && acceptedRow && validOverlap }?.let {
            ComposerSendViewportProjection(it, consumed.toFloat())
        }
    }

    /** Returns the clear measured height consumed by native centering, tail, selection and speech owners. */
    fun readingHeightPx(): Int {
        val native = listState.layoutInfo
        val (base, overlap) = measuredPadding
        val laidOutOverlap = (native.beforeContentPadding - base).coerceIn(0, overlap)
        // Geometry-only callers do not need a projected list or a filtered copy of every visible row.
        return native.viewportSize.height - laidOutOverlap.coerceIn(0, native.viewportSize.height)
    }

    /** Native newest-edge clamp, independent of a requested reading-start offset. */
    val isAtNaturalTail: Boolean
        get() = !listState.canScrollBackward

    /** Native oldest-edge clamp, where no older history remains beyond the top of the transcript. */
    val isAtOldestEdge: Boolean
        get() = !listState.canScrollForward

    /** Pixels remaining to reach the natural tail when item 0 is already the first visible item. */
    val tailDistancePx: Int?
        get() = listState.firstVisibleItemScrollOffset.takeIf { listState.firstVisibleItemIndex == 0 }

    /** Full measured height of the list's paint viewport, matching the bounds [edgeFade] paints over. */
    val paintHeightPx: Int
        get() = listState.layoutInfo.viewportSize.height

    /** A delayed append can already have retained the old newest key, keeping its native offset. */
    fun restsAtPreviousNewest(previousNewestKey: String): Boolean {
        if (isAtNaturalTail) return true
        val firstIndex = listState.firstVisibleItemIndex
        val firstRow = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstIndex }
        return listState.firstVisibleItemScrollOffset == 0 && firstRow?.key == previousNewestKey
    }

    /** Stores actual list coordinates; this never modifies or substitutes the native list's physical bounds. */
    fun onPaintViewportMeasured(coordinates: LayoutCoordinates) {
        val position = coordinates.positionInWindow()
        paintBoundsInWindow =
            Rect(
                position.x,
                position.y,
                position.x + coordinates.size.width,
                position.y + coordinates.size.height,
            )
    }

    /**
     * Intersects actual paint bounds with the current measured clear interval. Native scroll publishes new layout
     * info every frame, but the band only moves when the viewport or its padding does, so readers are woken only
     * by a real change.
     */
    val readingBoundsInWindow: Rect?
        get() = readingBounds.value

    private val readingBounds = derivedStateOf { currentReadingBoundsInWindow }

    /**
     * [readingBoundsInWindow] computed now, for row placement callbacks that read it without observing it. Every
     * row's callback runs on every scroll frame, after list writes that make the derived state re-check each of its
     * inputs, which costs more than computing the band directly.
     */
    val currentReadingBoundsInWindow: Rect?
        get() =
            paintBoundsInWindow?.let { bounds ->
                bounds.copy(bottom = (bounds.top + readingHeightPx()).coerceAtMost(bounds.bottom))
            }

    /** The transcript's edge mask, published by the modifier that paints it over these paint bounds. */
    val edgeFade = TranscriptEdgeFadeGeometry()

    /**
     * The interval where read aloud may rest a sentence: the clear reading interval, further narrowed
     * to where the painted edge mask is fully opaque.
     *
     * Only speech uses this. Touch, selection, reactions and the read watermark keep
     * [readingBoundsInWindow], where a row dimmed by the fade is still a real, visible target, but a
     * sentence being read has to be legible from its first line.
     *
     * A window too short for any opaque interval — the top fade and the composer band meet — falls back
     * to the reading bounds. An empty interval could never confirm a reveal, so follow would retry a
     * sentence it can never land, while the reading bounds keep the follow that worked there before.
     */
    val speechBoundsInWindow: Rect?
        get() {
            val paint = paintBoundsInWindow ?: return null
            val reading = readingBoundsInWindow ?: return null
            val opaque = edgeFade.opaqueRangePx(paint.height)
            val top = opaque?.let { (paint.top + it.start).coerceIn(reading.top, reading.bottom) }
            val bottom = opaque?.let { (paint.top + it.endInclusive).coerceAtMost(reading.bottom) }
            return if (top == null || bottom == null || bottom <= top) {
                reading
            } else {
                reading.copy(top = top, bottom = bottom)
            }
        }
}

/**
 * Read-only occlusion projection for native geometry consumers. Item offsets retain their physical coordinates;
 * the native LazyListState and its scroll writers remain untouched. Partial rows remain visible and usable.
 *
 * The transcript is reversed, so the composer occludes the list's low-offset
 * edge: the clear interval starts after the overlap rather than ending before it.
 */
internal fun conversationReadingLayoutInfo(
    native: LazyListLayoutInfo,
    overlapPx: Int,
): LazyListLayoutInfo {
    val overlap = overlapPx.coerceIn(0, native.viewportSize.height)
    if (overlap == 0) return native
    val clearStart = native.viewportStartOffset + overlap
    return object : LazyListLayoutInfo by native {
        override val viewportSize = IntSize(native.viewportSize.width, native.viewportSize.height - overlap)
        override val viewportStartOffset = clearStart
        override val beforeContentPadding = (native.beforeContentPadding - overlap).coerceAtLeast(0)
        override val visibleItemsInfo =
            native.visibleItemsInfo.filter {
                it.offset + it.size > clearStart && it.offset < native.viewportEndOffset
            }
    }
}

/**
 * The newest row the reader has actually had in front of them, or null when none has.
 *
 * [conversationReadingLayoutInfo] keeps a row that merely pokes past the chrome, which is right for
 * touch and for TalkBack, where a sliver is still a real target. It is wrong for the read watermark:
 * a few pixels above the composer is not a message anyone has read, and on open the transcript rests
 * with exactly that much of the next message showing. A row therefore has to clear the chrome
 * outright, unless it is taller than the clear viewport, in which case it is the only thing the
 * reader can be looking at.
 * [leadingSenderGapPx] excludes decorative spacing at the high-offset end of a reversed message row.
 *
 * [timelineListIndices] admits only real message rows. The transcript also emits error, paging and
 * spacer rows, and a trailing one of those maps past the end of the timeline, where the caller's
 * clamp would silently resolve it to the newest message and mark the whole conversation read.
 */
internal fun LazyListLayoutInfo.newestReadRow(
    timelineListIndices: IntRange,
    leadingSenderGapPx: (Any) -> Int = { 0 },
): LazyListItemInfo? =
    visibleItemsInfo.firstOrNull {
        if (it.index !in timelineListIndices) return@firstOrNull false
        val contentSize = it.size - leadingSenderGapPx(it.key).coerceIn(0, it.size)
        it.offset >= viewportStartOffset ||
            (contentSize >= viewportSize.height && it.offset + contentSize > viewportStartOffset)
    }

/**
 * Records the publication and padding consumed by this native list measure, including unchanged-total transitions.
 */
internal fun Modifier.measureConversationTimelinePadding(
    viewport: ConversationTimelineViewport,
    basePadding: Dp,
    foregroundOverlap: Dp,
    timelinePublication: List<TimelineMessage>,
    trailingRowCount: Int = 0,
): Modifier =
    layout { measurable, constraints ->
        val placeable =
            traceConversationUiSection(ConversationUiTrace.TRANSCRIPT_MEASURE) { measurable.measure(constraints) }
        // Match the native list's rounding of the combined padding before separating the composer overlap.
        val totalPaddingPx = (basePadding + foregroundOverlap).roundToPx()
        val overlapPx = foregroundOverlap.roundToPx()
        viewport.onPaddingMeasured(totalPaddingPx - overlapPx, overlapPx)
        viewport.onTimelineMeasured(timelinePublication, trailingRowCount)
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

/** Removes only the foreground overlap, leaving the existing top, horizontal and keyboard/panel inset owner. */
internal fun conversationUnderlayScaffoldPadding(
    padding: PaddingValues,
    overlap: Dp,
): PaddingValues =
    object : PaddingValues by padding {
        /** Bottom padding minus the overlap the foreground chrome covers, never negative. */
        override fun calculateBottomPadding() = (padding.calculateBottomPadding() - overlap).coerceAtLeast(0.dp)
    }

/**
 * Paints native rows beneath rounded foreground chrome, but rejects covered pointer targets and hidden semantics.
 *
 * One node per row, with no composition reads: native scroll moves every row each frame and rows keep crossing the
 * reading band's edges, so a crossing updates only this row's semantics instead of recomposing the row.
 */
internal fun Modifier.timelineReadingExposure(viewport: ConversationTimelineViewport) = then(ExposureElement(viewport))

private data class ExposureElement(
    val viewport: ConversationTimelineViewport,
) : ModifierNodeElement<TimelineReadingExposureNode>() {
    /** Attaches one row's exposure tracking. */
    override fun create() = TimelineReadingExposureNode(viewport)

    /** Points a reused row at [viewport] and re-reads its band. */
    override fun update(node: TimelineReadingExposureNode) = node.retarget(viewport)

    /** Names the modifier when inspecting the transcript. */
    override fun InspectorInfo.inspectableProperties() {
        name = "timelineReadingExposure"
    }
}

/**
 * Tracks the row's window span from placement and the band from an observed read, and hides the row's semantics
 * only while it lies wholly outside the band, as `clearAndSetSemantics` did when it was added and removed by
 * recomposition. Touches that land outside the band are consumed before the row sees them.
 */
private class TimelineReadingExposureNode(
    private var viewport: ConversationTimelineViewport,
) : DelegatingNode(),
    GlobalPositionAwareModifierNode,
    ObserverModifierNode {
    private val row = TimelineRowSpan()
    private var hiddenSemantics: HiddenRowSemanticsNode? = null

    private val covered =
        delegate(
            SuspendingPointerInputModifierNode {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (!row.placed) return@awaitEachGesture
                    val visible = viewport.readingBoundsInWindow ?: return@awaitEachGesture
                    val outside = down.position.y + row.top !in visible.top..<visible.bottom
                    if (outside) {
                        down.consume()
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                }
            },
        )

    /** Switches to [next], restarting the touch filter and re-reading the band only when it is a new viewport. */
    fun retarget(next: ConversationTimelineViewport) {
        if (next === viewport) return
        viewport = next
        covered.resetPointerInputHandler()
        refresh()
    }

    /** Reads the band, and observes it, as soon as the row joins the list. */
    override fun onAttach() = refresh()

    /** A reused row starts unplaced and exposed, as a freshly composed one did. */
    override fun onReset() {
        row.placed = false
        hiddenSemantics?.hidden = false
    }

    /**
     * Records the row's window span after each placement, which native scroll changes every frame. The band is
     * already observed, so this reads it without registering the read again for every row on every frame.
     */
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        row.top = coordinates.positionInWindow().y
        row.bottom = row.top + coordinates.size.height
        row.placed = true
        if (isAttached) expose(Snapshot.withoutReadObservation { viewport.currentReadingBoundsInWindow })
    }

    /** The band moved, so the row's exposure may have changed without the row moving. */
    override fun onObservedReadsChanged() = refresh()

    /** Re-reads the band under observation, so a later band change calls [onObservedReadsChanged], and re-exposes. */
    private fun refresh() {
        if (!isAttached) return
        var band: Rect? = null
        observeReads { band = viewport.readingBoundsInWindow }
        expose(band)
    }

    /** Undelegating does not refresh semantics, so the hiding node stays once added and only flips its flag. */
    private fun expose(band: Rect?) {
        val hidden = row.hiddenBy(band)
        val current = hiddenSemantics
        if (current != null) {
            current.hidden = hidden
        } else if (hidden) {
            hiddenSemantics = delegate(HiddenRowSemanticsNode())
        }
    }
}

/** While [hidden], adds what `clearAndSetSemantics { hideFromAccessibility() }` does: the row leaves accessibility. */
private class HiddenRowSemanticsNode :
    Modifier.Node(),
    SemanticsModifierNode {
    var hidden = true
        set(value) {
            if (field == value) return
            field = value
            if (isAttached) invalidateSemantics()
        }

    /** Drops the row's own semantics while hidden, as `clearAndSetSemantics` does. */
    override val shouldClearDescendantSemantics: Boolean
        get() = hidden

    /** Delegating does not invalidate semantics, so the node refreshes them when it joins the row. */
    override fun onAttach() = invalidateSemantics()

    /** Marks the hidden row as hidden from accessibility services. */
    override fun SemanticsPropertyReceiver.applySemantics() {
        if (hidden) hideFromAccessibility()
    }
}

/** A row's latest vertical span in window coordinates. */
private class TimelineRowSpan {
    var placed = false
    var top = 0f
    var bottom = 0f

    /** True when the row lies wholly outside the [clear] reading band. */
    fun hiddenBy(clear: Rect?): Boolean = placed && clear != null && (top >= clear.bottom || bottom <= clear.top)
}
