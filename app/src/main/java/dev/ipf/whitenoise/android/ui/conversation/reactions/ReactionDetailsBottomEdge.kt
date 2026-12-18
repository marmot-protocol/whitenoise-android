package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt

/** The conversation transcript's safe window bounds (composer top and pane horizontal edges) for the reactor card. */
internal class ReactionDetailsBottomEdge {
    var windowY by mutableStateOf<Int?>(null)
    var paneLeftPx by mutableStateOf<Int?>(null)
    var paneRightPx by mutableStateOf<Int?>(null)
}

/** The conversation's [ReactionDetailsBottomEdge], or `null` in hosts without a composer, such as previews. */
internal val LocalReactionDetailsBottomEdge = staticCompositionLocalOf<ReactionDetailsBottomEdge?> { null }

/**
 * Records where the bottom chrome starts and the conversation pane's horizontal window edges on the transcript area
 * this modifies, whose bottom [overlap] lies under that chrome. The reactor card stays above the composer and inside
 * the active pane.
 */
@Composable
internal fun Modifier.reactionDetailsBottomEdge(overlap: Dp): Modifier {
    val edge = LocalReactionDetailsBottomEdge.current ?: return this
    val overlapPx = with(LocalDensity.current) { overlap.roundToPx() }
    return onGloballyPositioned { coordinates ->
        if (!coordinates.isAttached) return@onGloballyPositioned
        val bounds = coordinates.boundsInWindow()
        edge.windowY = bounds.bottom.roundToInt() - overlapPx
        if (bounds.width > 0f) {
            edge.paneLeftPx = bounds.left.roundToInt()
            edge.paneRightPx = bounds.right.roundToInt()
        }
    }
}
