package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect

/** Layer transform keeping the real composer pill aligned inside the morphing bubble as it reveals. */
internal data class ComposerEditSurfaceTransform(
    val alpha: Float,
    val translationX: Float,
    val translationY: Float,
    val scaleX: Float,
    val scaleY: Float,
) {
    companion object {
        val Identity = ComposerEditSurfaceTransform(1f, 0f, 0f, 1f, 1f)
    }
}

/** Reveal the live composer underneath the still opaque bubble. */
internal fun editComposerSurfaceAlpha(progress: Float): Float {
    val elapsed = progress - EDIT_COMPOSER_REVEAL_START
    return (elapsed / EDIT_COMPOSER_REVEAL_SPAN).coerceIn(0f, 1f)
}

/** Fade the traveling shell as the real composer takes over. */
internal fun editShellAlpha(progress: Float): Float {
    val elapsed = progress - EDIT_SHELL_FADE_START
    return 1f - (elapsed / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
}

/** A sibling scales about its own center. Compensate so it follows the pill's center instead. */
internal fun ComposerEditSurfaceTransform.aroundPill(
    pill: Rect,
    action: Rect?,
): ComposerEditSurfaceTransform {
    if (action == null) return this
    val offset = action.center - pill.center
    return copy(
        translationX = translationX + offset.x * (scaleX - 1f),
        translationY = translationY + offset.y * (scaleY - 1f),
    )
}
