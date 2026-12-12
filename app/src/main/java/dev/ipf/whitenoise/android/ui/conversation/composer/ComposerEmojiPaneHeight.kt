package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/** Clears search-field focus once the keyboard that served emoji search finishes hiding. */
@Composable
internal fun rememberEmojiSearchImeDismiss(
    searchActive: Boolean,
    targetImePaneHeight: Dp,
    onClearFocus: () -> Unit,
) {
    val latestTarget by rememberUpdatedState(targetImePaneHeight)
    val latestClear by rememberUpdatedState(onClearFocus)
    LaunchedEffect(searchActive) {
        if (!searchActive) return@LaunchedEffect
        val imeShown = snapshotFlow { latestTarget > 0.dp }
        imeShown.first { it }
        imeShown.first { !it }
        latestClear()
    }
}

/**
 * Owns the composer emoji pane's animated height. Opening seeds from the live IME inset; closing
 * snaps to zero immediately when an already-open keyboard covers the pane so Back cannot flash it.
 */
@Composable
internal fun rememberComposerEmojiPaneHeightAnim(
    ownerKey: Any,
    showEmojiPane: Boolean,
    targetHeight: Dp,
    currentImePaneHeight: () -> Dp,
    onClosed: () -> Unit = {},
): Animatable<Dp, *> {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val latestTarget by rememberUpdatedState(targetHeight)
    val latestOnClosed by rememberUpdatedState(onClosed)
    val heightAnim = remember(ownerKey) { Animatable(0.dp, Dp.VectorConverter) }
    LaunchedEffect(showEmojiPane) { if (!showEmojiPane) latestOnClosed() }
    LaunchedEffect(showEmojiPane, heightAnim, animationsEnabled) {
        val motion = tween<Dp>(durationMillis = COMPOSER_EMOJI_PANE_MOTION_MILLIS, easing = FastOutSlowInEasing)
        if (!showEmojiPane) {
            if (!animationsEnabled || currentImePaneHeight() >= heightAnim.value) {
                heightAnim.snapTo(0.dp)
            } else {
                heightAnim.animateTo(0.dp, motion)
            }
            return@LaunchedEffect
        }
        if (animationsEnabled) {
            heightAnim.snapTo(maxOf(heightAnim.value, currentImePaneHeight()))
        }
        snapshotFlow { latestTarget }.collectLatest { target ->
            if (heightAnim.value != target) {
                if (animationsEnabled) heightAnim.animateTo(target, motion) else heightAnim.snapTo(target)
            }
        }
    }
    return heightAnim
}

/** The pane height drawn this frame while it replaces, or is replaced by, the keyboard. */
internal fun resolveRenderedEmojiPaneHeight(
    showEmojiPane: Boolean,
    animatedHeight: Dp,
    imePaneHeight: Dp,
): Dp =
    if (showEmojiPane) {
        maxOf(animatedHeight, imePaneHeight)
    } else {
        (animatedHeight - imePaneHeight).coerceAtLeast(0.dp)
    }

/**
 * This bottom inset above the navigation bar. It reads snapshot state, and the live IME inset changes on every
 * keyboard animation frame, so read it inside derived state, effects or layout rather than a composable body.
 */
internal fun WindowInsets.paneHeightAbove(
    navigation: WindowInsets,
    density: Density,
): Dp = with(density) { (getBottom(this) - navigation.getBottom(this)).coerceAtLeast(0).toDp() }
