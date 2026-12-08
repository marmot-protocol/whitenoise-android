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

/** The top of the conversation's bottom chrome in window pixels, which the reactor card stays above. */
internal class ReactionDetailsBottomEdge {
    var windowY by mutableStateOf<Int?>(null)
}

/** The conversation's [ReactionDetailsBottomEdge], or `null` in hosts without a composer, such as previews. */
internal val LocalReactionDetailsBottomEdge = staticCompositionLocalOf<ReactionDetailsBottomEdge?> { null }

/**
 * Records where the bottom chrome starts on the transcript area this modifies, whose bottom [overlap] lies under
 * that chrome. The composer and any bars above it start there, so the reactor card never covers them.
 */
@Composable
internal fun Modifier.reactionDetailsBottomEdge(overlap: Dp): Modifier {
    val edge = LocalReactionDetailsBottomEdge.current ?: return this
    val overlapPx = with(LocalDensity.current) { overlap.roundToPx() }
    return onGloballyPositioned { edge.windowY = it.boundsInWindow().bottom.roundToInt() - overlapPx }
}
