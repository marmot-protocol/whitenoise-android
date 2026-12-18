package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo

/**
 * Records actual row drawing in the uncovered viewport, never a prefetch measure or a hidden reveal frame.
 *
 * Placement coordinates are retained on the modifier node rather than in snapshot state so scrolling never triggers
 * per-frame recompositions or redundant draw invalidations.
 */
internal fun Modifier.membershipVisibleDraw(
    viewport: ConversationTimelineViewport,
    onVisibleDraw: () -> Unit,
): Modifier = then(MembershipVisibleDrawElement(viewport, onVisibleDraw))

private data class MembershipVisibleDrawElement(
    val viewport: ConversationTimelineViewport,
    val onVisibleDraw: () -> Unit,
) : ModifierNodeElement<MembershipVisibleDrawNode>() {
    /** Attaches visible-draw tracking for one timeline row. */
    override fun create() = MembershipVisibleDrawNode(viewport, onVisibleDraw)

    /** Retargets the modifier node and resets the one-shot draw latch if the viewport changed. */
    override fun update(node: MembershipVisibleDrawNode) {
        if (node.viewport !== viewport) node.resetVisibleLatch()
        node.viewport = viewport
        node.onVisibleDraw = onVisibleDraw
    }

    /** Exposes the modifier name to layout inspection tools. */
    override fun InspectorInfo.inspectableProperties() {
        name = "membershipVisibleDraw"
    }
}

private class MembershipVisibleDrawNode(
    var viewport: ConversationTimelineViewport,
    var onVisibleDraw: () -> Unit,
) : Modifier.Node(),
    GlobalPositionAwareModifierNode,
    DrawModifierNode {
    private var lastCoordinates: LayoutCoordinates? = null
    private var drawnVisible = false

    /** Clears the one-shot latch so a retargeted viewport observes the next visible draw. */
    fun resetVisibleLatch() {
        drawnVisible = false
    }

    /** Drops retained layout coordinates when the row detaches. */
    override fun onDetach() {
        lastCoordinates = null
        drawnVisible = false
    }

    /** Records coordinates off-snapshot and schedules one draw pass only when entering the uncovered band. */
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        lastCoordinates = coordinates
        if (drawnVisible) return
        val clear = Snapshot.withoutReadObservation { viewport.currentReadingBoundsInWindow } ?: return
        if (coordinates.isAttached && coordinates.boundsInWindow().overlaps(clear)) {
            invalidateDraw()
        }
    }

    /** Fires [onVisibleDraw] once actual row drawing overlaps the uncovered reading band. */
    override fun ContentDrawScope.draw() {
        drawContent()
        if (drawnVisible) return
        val clear = viewport.readingBoundsInWindow
        val bounds = lastCoordinates?.takeIf { it.isAttached }?.boundsInWindow()
        if (clear != null && bounds?.overlaps(clear) == true) {
            drawnVisible = true
            onVisibleDraw()
        }
    }
}
