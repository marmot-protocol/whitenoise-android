package dev.ipf.whitenoise.android.ui.design

import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutBlocker

// focusable = false keeps the soft keyboard up while this overlay is open.
// A focusable popup window steals window focus from the conversation's host
// window, and Android dismisses the IME when the window holding the focused
// composer loses focus. That collapse then removes the composer's imePadding,
// reflowing the transcript down by the keyboard height mid gesture — so a
// long-press popover lands at a shifted position rather than where the user
// pressed (#284). Same "modal UI fights the IME" family as the voice-record bar
// in #207, and Material3 ModalBottomSheet on simple conversation sheets (#1396).
//
// A non-focusable popup has two gaps versus focusable modal UI that we restore
// explicitly here, without re-focusing (which would collapse the IME again):
//   1. Back dismissal — Popup's dismissOnBackPress is a no-op while the popup is
//      non-focusable, so a Back press would fall through to the IME/activity
//      instead of closing the overlay. Where the platform delivers the app's
//      callbacks (platformBackCallbacksEnabled), a host-window overlay-priority
//      callback closes it before the IME's default-priority callback. Elsewhere,
//      and in preview/test hosts without a platform dispatcher, BackHandler does.
//   2. Outside-tap click-through — events outside a non-focusable popup are
//      delivered to the windows beneath it, so a dismiss tap would also activate
//      the underlying chat content (open a profile, a link, the media viewer,
//      etc.). A full-window, non-focusable scrim Popup placed below the
//      content popup consumes those taps: tapping it dismisses the overlay and
//      the press is consumed so it never reaches the transcript. The scrim is
//      itself non-focusable, so it preserves the open keyboard.
//
// Everything below is wrapped in a single zero-size Box so this composable
// always contributes exactly ONE (zero-height) child to the caller's layout,
// whether or not the overlay is open. Emitting the scrim + content popups as
// bare siblings only while expanded would otherwise add extra Arrangement gaps
// in spacedBy parents, visibly growing bubble height on long-press (#284 review).
// The popups themselves render in their own windows, so the Box stays zero-size
// either way.
private val keyboardSafePopupProperties =
    PopupProperties(
        focusable = false,
        // Callers own dismissal via the scrim tap handler and host BackHandler;
        // keep Popup's own outside-tap detection off so a single outside tap is
        // handled exactly once and consumed.
        dismissOnClickOutside = false,
        // Both popup windows can touch system-gesture edges. Let Android retain
        // those edges so gesture/predictive Back reaches the host BackHandler.
        excludeFromSystemGesture = false,
    )

/**
 * Bottom-anchors popup content to the host window. Use for simple sheets that
 * should overlay the conversation without stealing IME focus from the composer.
 *
 * [PopupPositionProvider] receives [windowSize] from the host view's visible
 * display frame (Compose default [PopupProperties.clippingEnabled]); with
 * `adjustResize` that frame already sits above the IME, so callers must not
 * subtract [WindowInsets.ime] again. When content is taller than the frame,
 * allow a negative y so the bottom edge stays pinned while the top is clipped.
 */
internal object BottomAnchoredPopupPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = (windowSize.width - popupContentSize.width) / 2
        val y = windowSize.height - popupContentSize.height
        return IntOffset(x, y)
    }
}

/**
 * Bottom-anchors popup content at [bottomY], a host-window y such as the composer's top edge, centered like
 * [BottomAnchoredPopupPositionProvider]. A [bottomY] below the visible frame, as when the keyboard has just covered
 * it, falls back to the frame's bottom. Callers bound the content's height, so its top is never pushed off screen.
 */
internal class AboveWindowYPopupPositionProvider(
    private val bottomY: Int,
) : PopupPositionProvider {
    /** Centers the content and ends it at [bottomY], or at the visible frame's bottom if that is higher. */
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = (windowSize.width - popupContentSize.width) / 2
        val y = minOf(bottomY, windowSize.height) - popupContentSize.height
        return IntOffset(x, y)
    }
}

/**
 * Registers [callback] at [priority] and returns its unregistration, letting a host route the overlay's
 * Back callback through its own seam instead of the view's [OnBackInvokedDispatcher].
 */
internal typealias KeyboardSafePopupBackRegistration = (priority: Int, callback: OnBackInvokedCallback) -> () -> Unit

/**
 * Shows [content] in a non-focusable popup above a full-window scrim that consumes outside taps as a
 * pure dismissal. [modifier] sizes the zero-content anchor the position provider receives, and
 * [backRegistration] replaces the platform dispatcher as the single Back owner where [platformBackCallbacksEnabled].
 * [consumeBack] runs first on Back and returns true when it handled Back itself, keeping the overlay open.
 * A measured overlay can supply [surfaceMotion] so its own drawing and geometry share the popup lifetime.
 * Set [guardContentInput] to false when the content gates its controls and handles outside dismissal separately.
 * The scrim is a localized "Dismiss" button for screen readers unless [scrimModifier] names it, so no caller leaves an
 * unnamed full-window target.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun KeyboardSafePopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    popupPositionProvider: PopupPositionProvider,
    modifier: Modifier = Modifier,
    scrimModifier: Modifier = Modifier,
    backRegistration: KeyboardSafePopupBackRegistration? = null,
    animateWindowContent: Boolean = true,
    consumeBack: () -> Boolean = { false },
    surfaceMotion: PopupSurfaceMotion? = null,
    guardContentInput: Boolean = true,
    ownsBack: () -> Boolean = { true },
    bottomAnchored: Boolean =
        popupPositionProvider === BottomAnchoredPopupPositionProvider ||
            popupPositionProvider is AboveWindowYPopupPositionProvider,
    content: @Composable PopupSurfaceMotion.() -> Unit,
) {
    val surface = surfaceMotion ?: rememberPopupSurfaceMotion(expanded = expanded, onDismiss = onDismissRequest)
    val requestDismiss = surface.dismiss
    val currentRequestDismiss by rememberUpdatedState(requestDismiss)
    val currentConsumeBack by rememberUpdatedState(consumeBack)
    val onBack = { if (!currentConsumeBack()) requestDismiss() }
    Box(modifier) {
        // Keep both nonfocusable windows and the scrim until the exit is drawn.
        if (!surface.visible) return@Box
        // Keys still reach the activity beneath a nonfocusable popup, so its shortcuts wait for it.
        HardwareShortcutBlocker()
        // Releasing Back during Edit must not rebuild the popup windows and their menu actions.
        val handleBack: @Composable () -> Unit = {
            val enabled = ownsBack()
            if (enabled && platformBackCallbacksEnabled()) {
                KeyboardSafePopupPlatformBackHandler(
                    priority = OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    backRegistration = backRegistration,
                    onBack = onBack,
                )
            } else if (enabled) {
                BackHandler(enabled = true, onBack = onBack)
            }
        }
        handleBack()
        // Scrim popup: composed before the content popup so content renders on top.
        // Fills the window and swallows any tap as a pure dismissal.
        val dismissLabel = stringResource(R.string.dismiss)
        Popup(
            properties = keyboardSafePopupProperties,
            onDismissRequest = requestDismiss,
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = surface.presence.value }
                        .semantics {
                            onClick(label = dismissLabel) {
                                requestDismiss()
                                true
                            }
                        }.then(scrimModifier)
                        // Defaults sit after the caller's modifier, whose own label and role win.
                        .semantics {
                            contentDescription = dismissLabel
                            role = Role.Button
                        }.pointerInput(Unit) {
                            detectTapGestures { currentRequestDismiss() }
                        },
            )
        }
        Popup(
            popupPositionProvider = popupPositionProvider,
            onDismissRequest = requestDismiss,
            properties = keyboardSafePopupProperties,
        ) {
            Box(
                (if (animateWindowContent) surface.modifier(bottomAnchored) else Modifier)
                    .then(if (guardContentInput) surface.inputModifier() else Modifier),
            ) { content(surface) }
        }
    }
}

/**
 * Whether the platform delivers the app's own [OnBackInvokedCallback]s. MainActivity opts in with the activity-level
 * `android:enableOnBackInvokedCallback`, which Android honours from 14. Android 13 reads only the application-level
 * flag, so it drops those callbacks and sends Back to the activity, where [BackHandler] receives it.
 */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun platformBackCallbacksEnabled(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

/** Registers one overlay Back callback — through [backRegistration] when given, else the view's dispatcher. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
@Suppress("FunctionNaming")
internal fun KeyboardSafePopupPlatformBackHandler(
    priority: Int,
    backRegistration: KeyboardSafePopupBackRegistration?,
    onBack: () -> Unit,
) {
    val currentOnBack by rememberUpdatedState(onBack)
    val backDispatcher = LocalView.current.findOnBackInvokedDispatcher()
    DisposableEffect(backDispatcher, backRegistration, priority) {
        val callback = OnBackInvokedCallback { currentOnBack() }
        val unregister =
            when {
                backRegistration != null -> backRegistration(priority, callback)
                backDispatcher != null -> {
                    backDispatcher.registerOnBackInvokedCallback(priority, callback)
                    val unregisterCallback: () -> Unit = { backDispatcher.unregisterOnBackInvokedCallback(callback) }
                    unregisterCallback
                }
                else -> null
            }
        onDispose { unregister?.invoke() }
    }
    if (backRegistration == null && backDispatcher == null) {
        BackHandler(enabled = true) { currentOnBack() }
    }
}
