package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalView
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.InteractionReport
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.diagnostics.PerformancePerceivedLoading

/**
 * Reports how long this loading indicator stays on screen, from its first draw until it leaves composition, as
 * `loading_visible` while a local diagnostics session is open. Draws nothing and is absent from release builds.
 */
internal fun Modifier.perceivedLoading(kind: PerformancePerceivedLoading): Modifier =
    if (BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS) this then PerceivedLoadingElement(kind) else this

/**
 * Marks the first frame this content draws while [enabled] as [kind]'s useful frame. Content inside a popup
 * passes [popupWindow], because the activity's frame metrics never see a popup's frames.
 */
internal fun Modifier.interactionUsefulDraw(
    kind: PerformanceInteraction,
    enabled: Boolean = true,
    popupWindow: Boolean = false,
): Modifier =
    if (BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS) {
        this then InteractionUsefulDrawElement(kind, enabled, popupWindow)
    } else {
        this
    }

/** Arms a fling probe when [state] starts a drag and settles it when scrolling stops. */
@Composable
@Suppress("FunctionNaming")
internal fun InteractionFlingProbe(
    state: ScrollableState,
    kind: PerformanceInteraction,
) {
    if (!BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS) return
    LaunchedEffect(state, kind) {
        snapshotFlow { state.isScrollInProgress }.collect { scrolling ->
            if (scrolling) InteractionPerformance.armFling(kind) else InteractionPerformance.flingStopped(kind)
        }
    }
}

private data class PerceivedLoadingElement(
    val kind: PerformancePerceivedLoading,
) : ModifierNodeElement<PerceivedLoadingNode>() {
    override fun create() = PerceivedLoadingNode(kind)

    override fun update(node: PerceivedLoadingNode) {
        node.kind = kind
    }
}

private class PerceivedLoadingNode(
    var kind: PerformancePerceivedLoading,
) : Modifier.Node(),
    DrawModifierNode {
    private var firstDrawNanos = 0L

    override fun ContentDrawScope.draw() {
        drawContent()
        if (firstDrawNanos == 0L) firstDrawNanos = System.nanoTime()
    }

    override fun onDetach() {
        val shownAt = firstDrawNanos
        firstDrawNanos = 0L
        if (shownAt != 0L && InteractionPerformance.sessionOpen) {
            InteractionReport.loadingVisible(kind, System.nanoTime() - shownAt)
        }
    }
}

private data class InteractionUsefulDrawElement(
    val kind: PerformanceInteraction,
    val enabled: Boolean,
    val popupWindow: Boolean,
) : ModifierNodeElement<InteractionUsefulDrawNode>() {
    override fun create() = InteractionUsefulDrawNode(kind, enabled, popupWindow)

    override fun update(node: InteractionUsefulDrawNode) {
        val enabling = enabled && !node.enabled
        node.kind = kind
        node.enabled = enabled
        node.popupWindow = popupWindow
        if (enabling) node.onEnabled()
    }
}

private class InteractionUsefulDrawNode(
    var kind: PerformanceInteraction,
    var enabled: Boolean,
    var popupWindow: Boolean,
) : Modifier.Node(),
    DrawModifierNode,
    CompositionLocalConsumerModifierNode {
    override fun onAttach() {
        // New content draws anyway; only a popup needs its probe armed before that first draw.
        if (enabled && popupWindow) onEnabled()
    }

    /**
     * Runs before the frame that first draws this content while enabled. A popup arms its pre-draw probe now; other
     * content redraws, painting the same pixels, so its draw sees that frame.
     */
    fun onEnabled() {
        when {
            !isAttached || !InteractionPerformance.collecting -> Unit
            popupWindow -> InteractionPerformance.armPopupFrame(kind, currentValueOf(LocalView))
            else -> invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (enabled && !popupWindow && InteractionPerformance.collecting) InteractionPerformance.usefulFrame(kind)
    }
}
