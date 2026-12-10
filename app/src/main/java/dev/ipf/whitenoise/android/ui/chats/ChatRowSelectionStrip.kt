package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

private const val SELECTION_STRIP_MILLIS = 160
private const val SELECTION_STRIP_MIN_SCALE = 0.85f
private val SELECTION_INDICATOR_SIZE = 24.dp
private val SELECTION_INDICATOR_GAP = 8.dp

/** Keeps settled strip width during entry/exit so visible chat rows never reflow text per frame. */
@Composable
@Suppress("FunctionNaming")
internal fun ChatRowSelectionStrip(
    selectionMode: Boolean,
    selected: Boolean,
) {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val target = if (selectionMode) 1f else 0f
    val progress =
        animateFloatAsState(
            target,
            if (animationsEnabled) tween(SELECTION_STRIP_MILLIS) else snap(),
            label = "chat selection strip",
        )
    // Ordinary rows compose no checkbox; an exiting strip stays until its draw transition settles.
    val exiting by remember(progress) { derivedStateOf { progress.value > 0f } }
    if (!selectionMode && !exiting) return
    val layoutSign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f
    val travelPx = with(LocalDensity.current) { (SELECTION_INDICATOR_SIZE + SELECTION_INDICATOR_GAP).toPx() }
    Box(
        modifier =
            Modifier
                .clipToBounds()
                .padding(end = SELECTION_INDICATOR_GAP)
                .size(SELECTION_INDICATOR_SIZE)
                .graphicsLayer {
                    val fraction = if (animationsEnabled) progress.value else target
                    val scale = lerp(SELECTION_STRIP_MIN_SCALE, 1f, fraction)
                    alpha = fraction
                    scaleX = scale
                    scaleY = scale
                    translationX = layoutSign * travelPx * (1f - fraction)
                },
    ) {
        ChatRowSelectionIndicator(selected)
    }
}
