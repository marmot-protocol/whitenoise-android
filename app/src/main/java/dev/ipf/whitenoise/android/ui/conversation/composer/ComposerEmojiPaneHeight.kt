package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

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
