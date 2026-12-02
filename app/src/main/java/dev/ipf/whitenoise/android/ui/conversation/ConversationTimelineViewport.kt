package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.diagnostics.ChatViewportProbe
import dev.ipf.whitenoise.android.state.TimelineMessage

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
    private var measuredTimelinePublication: List<TimelineMessage>? = null
    private var measuredNativeLayout: LazyListLayoutInfo? = null
    val senderGapMeasurements = ConversationSenderGapMeasurements()

    /** A committed controller page is presentable only after its matching composition has measured. */
    fun hasMeasuredTimeline(publication: List<TimelineMessage>): Boolean = measuredTimelinePublication === publication

    /** Acknowledges the immutable publication captured by the completed native list measure. */
    fun onTimelineMeasured(publication: List<TimelineMessage>) {
        measuredTimelinePublication = publication
        // Capture the completed native object without subscribing this outer measure to its publication.
        measuredNativeLayout = Snapshot.withoutReadObservation { listState.layoutInfo }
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
        ChatViewportProbe.record("composer") {
            "foreground=$foregroundHeightPx compact=$compactHeightPx"
        }
        this.foregroundHeightPx = foregroundHeightPx.coerceAtLeast(0)
        if (compactHeightPx > 0) this.compactHeightPx = compactHeightPx
    }

    /** Includes keyboard/custom panel clearance, permitting overlap only within the measured foreground. */
    fun onBottomChromeMeasured(heightPx: Int) {
        ChatViewportProbe.record("bottom") { "height=$heightPx" }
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
        ChatViewportProbe.record("place") {
            "origin=$position physical=${coordinates.size} clipped=${coordinates.boundsInWindow()}"
        }
    }

    /** Samples the completed native measure from the existing draw pass. */
    fun traceDraw(width: Int, height: Int, revealed: Boolean) {
        ChatViewportProbe.record("draw") {
            Snapshot.withoutReadObservation {
                val native = listState.layoutInfo
                val newest = native.visibleItemsInfo.firstOrNull { it.index == 0 }
                "size=${width}x$height gate=$revealed native=${native.viewportSize} " +
                    "range=${native.viewportStartOffset}..${native.viewportEndOffset} " +
                    "padding=${native.beforeContentPadding},${native.afterContentPadding} " +
                    "rows=${native.visibleItemsInfo.size}/${native.totalItemsCount} " +
                    "first=${listState.firstVisibleItemIndex}:${listState.firstVisibleItemScrollOffset} " +
                    "newest=${newest?.offset}:${newest?.size} " +
                    "scroll=${listState.canScrollBackward},${listState.canScrollForward},${listState.isScrollInProgress}"
            }
        }
    }

    /** Intersects actual paint bounds with the current measured clear interval. */
    val readingBoundsInWindow: Rect?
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
    floatingTailPadding: ConversationFloatingTailPadding? = null,
): Modifier =
    layout { measurable, constraints ->
        val tailClearance = floatingTailPadding?.measure(constraints.maxHeight, foregroundOverlap, this) ?: 0.dp
        ChatViewportProbe.record("send-fast-native-start") {
            "rows=${timelinePublication.size} pending=${timelinePublication.lastOrNull()?.isPendingSend == true} reserve=$tailClearance"
        }
        val placeable =
            traceConversationUiSection(ConversationUiTrace.TRANSCRIPT_MEASURE) { measurable.measure(constraints) }
        // Match the native list's rounding of the combined padding before separating the composer overlap.
        val totalPaddingPx = (basePadding + foregroundOverlap + tailClearance).roundToPx()
        val overlapPx = foregroundOverlap.roundToPx()
        viewport.onPaddingMeasured(totalPaddingPx - overlapPx, overlapPx)
        viewport.onTimelineMeasured(timelinePublication)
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

/** Paints native rows beneath rounded foreground chrome, but rejects covered pointer targets and hidden semantics. */
@Composable
internal fun Modifier.timelineReadingExposure(viewport: ConversationTimelineViewport): Modifier {
    var bounds by remember { mutableStateOf<Rect?>(null) }
    // Native scroll changes both row coordinates and layoutInfo every frame. Composition only
    // needs the exposure transition; pointer hit testing below still reads the current geometry.
    val hidden by remember(viewport) {
        derivedStateOf {
            val clear = viewport.readingBoundsInWindow
            bounds?.let { row -> clear != null && (row.top >= clear.bottom || row.bottom <= clear.top) } == true
        }
    }
    return this
        .onGloballyPositioned {
            val position = it.positionInWindow()
            bounds = Rect(position.x, position.y, position.x + it.size.width, position.y + it.size.height)
        }.then(if (hidden) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)
        .pointerInput(viewport) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val rowTop = bounds?.top ?: return@awaitEachGesture
                val visible = viewport.readingBoundsInWindow ?: return@awaitEachGesture
                val outside = down.position.y + rowTop !in visible.top..<visible.bottom
                if (outside) {
                    ChatViewportProbe.record("reject", always = true) {
                        "rowY=$rowTop localY=${down.position.y} reading=$visible"
                    }
                    down.consume()
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            }
        }
}
