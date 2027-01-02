package dev.ipf.whitenoise.android.ui.design

import android.view.WindowManager
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutBlocker
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** One popup lifetime and growth owner; no Material DropdownMenu transition is nested inside it. */
@Composable
// Compose naming; popup focus, Back registration, and exit lifetime remain one surface owner.
@Suppress("FunctionNaming", "LongMethod")
internal fun AnimatedDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    offset: DpOffset = DpOffset.Zero,
    scrollState: ScrollState = rememberScrollState(),
    shape: Shape = MenuDefaults.shape,
    containerColor: Color = MenuDefaults.containerColor,
    border: BorderStroke? = null,
    keyboardPreserving: Boolean = false,
    backRegistration: KeyboardSafePopupBackRegistration? = null,
    anchorSpacing: Dp = 0.dp,
    content: @Composable ColumnScope.(PopupSurfaceMotion) -> Unit,
) {
    val position = rememberDropdownAnchorPosition(offset, anchorSpacing)

    val body: @Composable (PopupSurfaceMotion) -> Unit = { surface ->
        Surface(
            modifier = modifier.then(surface.inputModifier()),
            shape = shape,
            color = containerColor,
            tonalElevation = MenuDefaults.TonalElevation,
            shadowElevation = MenuDefaults.ShadowElevation,
            border = border,
        ) {
            Column(
                contentModifier
                    .padding(vertical = WhiteNoiseSpacing.Related)
                    .boundedIntrinsicWidth(IntrinsicSize.Max)
                    .verticalScroll(scrollState),
            ) { content(surface) }
        }
    }
    val surface = rememberPopupSurfaceMotion(expanded, onDismissRequest, inputDuringEntry = true)
    if (surface.visible) {
        // Once the owner closes the menu, as a row that acts on the tap does, the exit only draws: keys, Back, focus
        // and taps, including those under the fading menu, return to the screen the action may have opened.
        val modal = expanded
        val focusable = modal && !keyboardPreserving
        // A keyboard-preserving menu leaves keys with the activity, so its shortcuts wait for the menu.
        if (modal) HardwareShortcutBlocker()
        if (keyboardPreserving && modal) {
            if (platformBackCallbacksEnabled()) {
                KeyboardSafePopupPlatformBackHandler(
                    priority = OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    backRegistration = backRegistration,
                    onBack = surface.dismiss,
                )
            } else {
                BackHandler { surface.dismiss() }
            }
            Popup(
                onDismissRequest = surface.dismiss,
                properties =
                    PopupProperties(
                        focusable = false,
                        dismissOnClickOutside = false,
                        excludeFromSystemGesture = false,
                    ),
            ) {
                Box(rememberDropdownScrimModifier(surface.dismiss))
            }
        }
        Popup(
            position,
            onDismissRequest = surface.dismiss,
            properties =
                PopupProperties(
                    flags = menuWindowFlags(focusable = focusable, touchable = modal),
                    dismissOnClickOutside = focusable,
                    excludeFromSystemGesture = !keyboardPreserving,
                ),
        ) {
            Box(surface.modifier()) { body(surface) }
        }
    }
}

/** Resolves the popup offsets and window margins at the current display density. */
@Composable
private fun rememberDropdownAnchorPosition(
    offset: DpOffset,
    anchorSpacing: Dp,
): DropdownAnchorPositionProvider {
    val density = LocalDensity.current
    return remember(density, offset, anchorSpacing) {
        with(density) {
            DropdownAnchorPositionProvider(
                dx = offset.x.roundToPx(),
                dy = offset.y.roundToPx(),
                verticalMargin = 48.dp.roundToPx(),
                horizontalMargin = WhiteNoiseSpacing.Related.roundToPx(),
                anchorSpacing = anchorSpacing.roundToPx(),
            )
        }
    }
}

/** Keeps an outside tap active while the menu's dismiss callback changes. */
@Composable
private fun rememberDropdownScrimModifier(onDismiss: () -> Unit): Modifier {
    val dismiss by rememberUpdatedState(onDismiss)
    return Modifier.fillMaxSize().pointerInput(Unit) {
        detectTapGestures { dismiss() }
    }
}

/** Compose's default popup window flags (clipped, secure policy inherited), plus not-touchable for an exiting menu. */
private fun menuWindowFlags(
    focusable: Boolean,
    touchable: Boolean,
): Int {
    var flags = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
    if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    return flags
}

/** Below-anchor placement with room for the outline and shadow when the menu fits. */
internal class DropdownAnchorPositionProvider(
    private val dx: Int,
    private val dy: Int,
    private val verticalMargin: Int,
    private val horizontalMargin: Int,
    private val anchorSpacing: Int = 0,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val offsetX = if (layoutDirection == LayoutDirection.Ltr) dx else -dx
        val left = anchorBounds.left + offsetX
        val right = anchorBounds.right - popupContentSize.width + offsetX
        val edge = windowSize.width - popupContentSize.width
        val fallback = (if (anchorBounds.center.x < windowSize.width / 2) 0 else edge) + offsetX
        val xs =
            if (layoutDirection == LayoutDirection.Ltr) {
                listOf(left, right, fallback)
            } else {
                listOf(right, left, fallback)
            }
        val anchoredX =
            xs.firstOrNull { it >= 0 && it + popupContentSize.width <= windowSize.width }
                ?: if (popupContentSize.width >= windowSize.width) {
                    Alignment.CenterHorizontally.align(popupContentSize.width, windowSize.width, layoutDirection)
                } else {
                    fallback.coerceIn(0, edge)
                }
        val x =
            if (edge >= 2 * horizontalMargin) {
                anchoredX.coerceIn(horizontalMargin, edge - horizontalMargin)
            } else {
                anchoredX
            }
        val below = anchorBounds.bottom + anchorSpacing + dy
        val above = anchorBounds.top - popupContentSize.height - anchorSpacing + dy
        val center = anchorBounds.top - Alignment.CenterVertically.align(0, popupContentSize.height) + dy
        val verticalEdge =
            (if (anchorBounds.center.y < windowSize.height / 2) 0 else windowSize.height - popupContentSize.height) + dy
        val bottom = windowSize.height - popupContentSize.height - verticalMargin
        val y =
            listOf(below, above, center, verticalEdge).firstOrNull {
                it >= verticalMargin && it + popupContentSize.height <= windowSize.height - verticalMargin
            } ?: if (popupContentSize.height >= windowSize.height - 2 * verticalMargin) {
                Alignment.CenterVertically.align(popupContentSize.height, windowSize.height)
            } else {
                verticalEdge.coerceIn(verticalMargin, bottom)
            }
        return IntOffset(x, y)
    }
}
