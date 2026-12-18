package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider

/**
 * Gives the overlay the whole popup window rather than a window cut to its own content.
 *
 * The stack used to be its own window, sized to what it drew, so where it sat was a window
 * position and nothing inside the overlay could change it. Handing it the window instead makes
 * the resting place a layout decision, which is what lets the stack travel through the frame.
 */
internal object FocusedMessageOverlayFrameProvider : PopupPositionProvider {
    /** The overlay always starts at the window origin; the stack positions itself within it. */
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = IntOffset.Zero
}
