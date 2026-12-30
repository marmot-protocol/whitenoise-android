package dev.ipf.whitenoise.android.ui.common

import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsRouteEndpoint
import dev.ipf.whitenoise.android.ui.settings.drawRouteContour
import dev.ipf.whitenoise.android.ui.theme.ConnectedRowShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseElevation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledRowSeamColor
import androidx.compose.ui.graphics.lerp as lerpColor

/** Material keeps its native window, focus and layout; one lifetime owns growth and terminal actions. */
@Composable
// One native body's measurement and presentation feed the existing popup lifetime.
@Suppress("FunctionNaming", "LongParameterList", "LongMethod", "CyclomaticComplexMethod")
internal fun AnimatedAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable PopupSurfaceMotion.() -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable PopupSurfaceMotion.() -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable PopupSurfaceMotion.() -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
    dismissEnabled: () -> Boolean = { true },
    onDismissStart: () -> Unit = {},
    ownerKey: Any? = LocalSettingsCardMorph.current,
    source: PopupSourceActivation? = null,
    border: BorderStroke? = null,
    presentationReady: Boolean = true,
    closeKey: Any? = Unit,
    onDismissStep: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val appWindowWidth = LocalWindowInfo.current.containerDpSize.width
    val measured = source != null && rememberSystemAnimationsEnabled()
    var nativeWidth by remember(source) { mutableStateOf<Dp?>(null) }
    var destination by remember(source) { mutableStateOf(Rect.Zero) }
    var dialogView by remember(source) { mutableStateOf<View?>(null) }
    var windowReady by remember(source) { mutableStateOf(false) }
    var sourceCurrent by remember(source) { mutableStateOf(true) }
    val sourceEligible = measured && sourceCurrent
    val ready = (!sourceEligible || windowReady) && presentationReady
    lateinit var surface: PopupSurfaceMotion
    val invalidateStaleSource = {
        if (sourceCurrent && source != null && !source.isCurrent()) {
            sourceCurrent = false
            surface.invalidateSource()
        }
    }
    surface =
        rememberPopupSurfaceMotion(
            true,
            onDismissRequest,
            ownerKey = source?.ownerKey ?: ownerKey,
            dismissEnabled = dismissEnabled,
            onDismissStart = onDismissStart,
            presentationReady = ready,
            closeKey = closeKey,
            onCloseStart = { invalidateStaleSource() },
        )
    if (!surface.visible) return
    // Frames read presence in layout and draw; composition only needs the moment the morph ends.
    val morphing by remember(source, measured, surface.presence) {
        derivedStateOf { measured && sourceCurrent && surface.presence.value < 1f }
    }
    LaunchedEffect(source, morphing) { if (morphing) invalidateStaleSource() }
    DisposableEffect(source, measured, surface.presence) {
        // Read the same readiness and clock as the renderer, including preparation and fallback.
        source?.let { activation ->
            activation.contourOwnership = {
                measured && windowReady && sourceCurrent && activation.isCurrent() && surface.presence.value < 1f
            }
        }
        onDispose { source?.contourOwnership = null }
    }
    AlertDialog(
        onDismissRequest = { surface.dismissOrReturn(onDismissStep) },
        confirmButton = {
            val view = LocalView.current
            androidx.compose.runtime.SideEffect { dialogView = view }
            DialogWindowMotion(surface.presence)
            val window = (view.parent as? DialogWindowProvider)?.window
            val nativeWindowSize = remember(window) { window?.attributes?.let { it.width to it.height } }
            var windowExpanded by remember(window) { mutableStateOf(false) }
            LaunchedEffect(window, nativeWidth, measured, sourceCurrent) {
                if (sourceEligible && window != null && nativeWidth != null) {
                    // Retain Material's ordinary measured width; only its native drawing window expands.
                    destination = Rect.Zero
                    window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    windowExpanded = true
                    withFrameNanos { }
                    withFrameNanos { }
                    windowReady = !destination.isEmpty
                    if (!windowReady) {
                        // A missing native measurement must not leave a hidden, focusable modal mounted.
                        sourceCurrent = false
                        surface.invalidateSource()
                    }
                } else if (!sourceEligible && windowExpanded && nativeWindowSize != null) {
                    windowExpanded = false
                    window?.setLayout(nativeWindowSize.first, nativeWindowSize.second)
                }
            }
            confirmButton(surface)
        },
        modifier =
            Modifier
                .dialogWidthBounds(appWindowWidth)
                .then(
                    if (sourceEligible) {
                        Modifier.graphicsLayer { alpha = if (ready) 1f else 0f }
                    } else {
                        surface.modifier()
                    },
                ).then(surface.inputModifier())
                .then(if (sourceEligible && nativeWidth != null) Modifier.requiredWidth(nativeWidth!!) else Modifier)
                .onGloballyPositioned { coordinates ->
                    if (measured) {
                        if (nativeWidth == null) nativeWidth = with(density) { coordinates.size.width.toDp() }
                        dialogView?.let { destination = coordinates.motionBoundsOnScreen(it) }
                        invalidateStaleSource()
                    }
                }.then(
                    if (morphing && source != null) {
                        Modifier.popupSourceReveal(source, destination, surface.presence, shape, containerColor, border)
                    } else {
                        Modifier
                    },
                ).then(if (!morphing && border != null) Modifier.border(border, shape) else Modifier)
                .then(modifier),
        dismissButton = dismissButton?.let { slot -> { slot(surface) } },
        icon = icon,
        title = title,
        text = text?.let { slot -> { slot(surface) } },
        shape = shape,
        containerColor = if (morphing) Color.Transparent else containerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = if (morphing) WhiteNoiseElevation.None else tonalElevation,
        properties = properties.withoutPlatformDefaultWidth(),
    )
}

/** Back and outside taps may leave a nested step, but must never replace a terminal action during exit. */
private fun PopupSurfaceMotion.dismissOrReturn(onDismissStep: (() -> Unit)?) {
    if (onDismissStep == null) {
        dismiss()
    } else if (acceptsInput) {
        onDismissStep()
    }
}

/**
 * Configures the dialog window once on attach: disables platform window animations and applies [dimAmount] (or the
 * window's existing dim) without per-frame `WindowManager.relayoutWindow` IPCs.
 */
@Composable
internal fun DialogWindowMotion(
    @Suppress("UNUSED_PARAMETER") presence: State<Float>,
    dimAmount: Float? = null,
) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val dim = remember(window, dimAmount) { dimAmount ?: window.attributes.dimAmount }
    // This window belongs to the Dialog and is destroyed with it. Restoring native exit
    // animation or dim on disposal would flash after our final transparent frame.
    DisposableEffect(window, dim) {
        window.setWindowAnimations(0)
        if (window.attributes.dimAmount != dim) window.setDimAmount(dim)
        onDispose {}
    }
}

/** Custom Material dialog bodies use the same window lifetime without changing submission semantics. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun AnimatedBasicAlertDialog(
    onDismissRequest: () -> Unit,
    ownerKey: Any? = LocalSettingsCardMorph.current,
    dismissEnabled: () -> Boolean = { true },
    content: @Composable PopupSurfaceMotion.() -> Unit,
) {
    val appWindowWidth = LocalWindowInfo.current.containerDpSize.width
    val surface =
        rememberPopupSurfaceMotion(
            true,
            onDismissRequest,
            ownerKey = ownerKey,
            dismissEnabled = dismissEnabled,
            inputDuringEntry = true,
        )
    if (!surface.visible) return
    androidx.compose.material3.BasicAlertDialog(
        onDismissRequest = surface.dismiss,
        modifier = Modifier.dialogWidthBounds(appWindowWidth).then(surface.modifier()).then(surface.inputModifier()),
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        DialogWindowMotion(surface.presence)
        content(surface)
    }
}

/** A frozen real activation; geometry belongs to its source view and current native window. */
internal class PopupSourceActivation private constructor(
    val ownerKey: Any,
    val endpoint: SettingsRouteEndpoint,
    private val current: () -> Boolean,
) {
    fun isCurrent(): Boolean = current()

    // A live view of the dialog's presentation owner, released with that renderer.
    internal var contourOwnership by mutableStateOf<(() -> Boolean)?>(null)
    val ownsContour: Boolean get() = contourOwnership?.invoke() == true

    companion object {
        // Keep each invalid source rejection visible at the capture boundary.
        @Suppress("LongParameterList", "ReturnCount")
        fun capture(
            ownerKey: Any,
            coordinates: LayoutCoordinates?,
            view: View,
            shape: Shape,
            fill: Color,
            border: BorderStroke?,
            density: Density,
            direction: LayoutDirection,
        ): PopupSourceActivation? {
            if (coordinates == null || !coordinates.isAttached) return null
            val bounds = coordinates.motionBoundsOnScreen(view)
            if (bounds.isEmpty ||
                !listOf(bounds.left, bounds.top, bounds.right, bounds.bottom).all { it.isFinite() }
            ) {
                return null
            }
            val corners = shape.popupCorners(bounds.size, direction, density) ?: return null
            val windowToken = view.windowToken
            val windowBounds = android.graphics.Rect().also { view.getWindowVisibleDisplayFrame(it) }
            val outline = (border?.brush as? SolidColor)?.value ?: Color.Transparent
            val endpoint =
                SettingsRouteEndpoint(
                    ownerKey,
                    ownerKey,
                    bounds,
                    corners,
                    fill,
                    outline,
                    (shape as? ConnectedRowShape)?.first ?: true,
                    (shape as? ConnectedRowShape)?.last ?: true,
                    amoledRowSeamColor(outline),
                )
            return PopupSourceActivation(ownerKey, endpoint) {
                sourceWindowIsCurrent(view, coordinates, windowToken, bounds, windowBounds)
            }
        }
    }
}

private fun Shape.popupCorners(
    size: androidx.compose.ui.geometry.Size,
    direction: LayoutDirection,
    density: Density,
): RoundRect? =
    when (val outline = createOutline(size, direction, density)) {
        is Outline.Rounded -> outline.roundRect
        is Outline.Rectangle -> RoundRect(outline.rect)
        is Outline.Generic -> null
    }

/** Only the contour moves; Material's original content is revealed at its native, unscaled position. */
private fun Modifier.popupSourceReveal(
    source: PopupSourceActivation,
    destination: Rect,
    presence: State<Float>,
    shape: Shape,
    fill: Color,
    border: BorderStroke?,
): Modifier =
    drawWithContent {
        if (destination.isEmpty) return@drawWithContent
        val p = presence.value.coerceIn(0f, 1f)
        val bounds = lerp(source.endpoint.bounds, destination, p).translate(-destination.topLeft)
        val target = shape.popupCorners(size, layoutDirection, this) ?: return@drawWithContent

        fun corner(
            a: CornerRadius,
            b: CornerRadius,
        ) = CornerRadius(a.x + (b.x - a.x) * p, a.y + (b.y - a.y) * p)
        val contour =
            RoundRect(
                bounds.left,
                bounds.top,
                bounds.right,
                bounds.bottom,
                corner(source.endpoint.corners.topLeftCornerRadius, target.topLeftCornerRadius),
                corner(source.endpoint.corners.topRightCornerRadius, target.topRightCornerRadius),
                corner(source.endpoint.corners.bottomRightCornerRadius, target.bottomRightCornerRadius),
                corner(source.endpoint.corners.bottomLeftCornerRadius, target.bottomLeftCornerRadius),
            )
        val path = Path().apply { addRoundRect(contour) }
        drawPath(path, lerpColor(source.endpoint.fill, fill, p))
        val content = this
        val contentAlpha = surfaceMorphCardAlpha(p)
        if (contentAlpha > 0f) {
            clipPath(path) {
                // No scale or relocated final hit boxes. The input gate remains closed until settlement.
                drawAtAlpha(bounds, contentAlpha) { content.drawContent() }
            }
        }
        val targetColor = (border?.brush as? SolidColor)?.value ?: Color.Transparent
        val stroke = lerpColor(source.endpoint.outline, targetColor, p)
        drawRouteContour(bounds, contour, path, source.endpoint.copy(outline = stroke), p, stroke)
    }

/** Compare against the original activation snapshot; never recapture the source. */
private fun sourceWindowIsCurrent(
    view: View,
    coordinates: LayoutCoordinates,
    windowToken: android.os.IBinder?,
    bounds: Rect,
    windowBounds: android.graphics.Rect,
): Boolean =
    view.isAttachedToWindow &&
        view.windowToken == windowToken &&
        coordinates.isAttached &&
        coordinates.motionBoundsOnScreen(view) == bounds &&
        android.graphics.Rect().also { view.getWindowVisibleDisplayFrame(it) } == windowBounds

/** Material's widest dialog surface. */
private val DialogMaxWidth = 560.dp

/** The gap kept to each edge of the app window: content that fills its width leaves a 328 dp surface at 360 dp. */
private val DialogMinSideMargin = WhiteNoiseSpacing.CompactScreenMargin

/** The widest a dialog surface may be over an app window [windowWidth] wide: 560 dp, and 16 dp clear of each edge. */
internal fun dialogMaxWidth(windowWidth: Dp): Dp {
    val insetWidth = (windowWidth - DialogMinSideMargin * 2).coerceAtLeast(0.dp)
    return minOf(DialogMaxWidth, insetWidth)
}

/**
 * Caps a dialog surface at [dialogMaxWidth] of the app window it opens over. Material only bounds the surface to
 * 280–560 dp, so content that fills its width reaches both screen edges wherever the dialog window spans the screen.
 * Android often narrows dialog windows already, so this is only a maximum: it never takes a second margin from a
 * window the platform has inset. [windowWidth] is the app window's width, read where the dialog is composed, not the
 * width the dialog window offers its content.
 */
internal fun Modifier.dialogWidthBounds(windowWidth: Dp): Modifier = widthIn(max = dialogMaxWidth(windowWidth))

/**
 * Shared dialogs already bound their own width via [dialogWidthBounds]; disabling platform default width avoids
 * `ViewRootImpl.measureHierarchy`'s `config_prefDialogWidth` (320 dp) probe bouncing against wider dialogs on layout.
 */
private fun DialogProperties.withoutPlatformDefaultWidth(): DialogProperties =
    if (!usePlatformDefaultWidth) {
        this
    } else {
        DialogProperties(
            dismissOnBackPress = dismissOnBackPress,
            dismissOnClickOutside = dismissOnClickOutside,
            securePolicy = securePolicy,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = decorFitsSystemWindows,
        )
    }
