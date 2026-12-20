package dev.ipf.whitenoise.android.ui.settings

import android.view.View
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphCard
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.theme.ConnectedRowShape
import dev.ipf.whitenoise.android.ui.theme.amoledRowSeamColor
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlin.math.ceil

/** Whether native surfaces in borderless themes should still measure card bounds for a landing bubble. */
internal val LocalSettingsMeasureBubbleCards = staticCompositionLocalOf { false }

/** Retains the rectangle reported by a launcher without an outlined row. */
@Composable
internal fun rememberSettingsRouteClick(onClick: () -> Unit) = rememberSettingsRouteClick(null, null, onClick)

/** Capture the actual activating row, including its scrolled position, before navigation changes it. */
@Composable
// Reject missing route owners before installing the attached-origin callback.
@Suppress("ReturnCount", "CyclomaticComplexMethod")
internal fun rememberSettingsRouteClick(
    context: SettingsRowContext?,
    routeKey: Any?,
    onClick: () -> Unit,
): Pair<Modifier, () -> Unit> {
    if (context != null && routeKey == null) return Modifier to onClick
    val morph = LocalSettingsCardMorph.current ?: return Modifier to onClick
    val page = morph.page ?: return Modifier to onClick
    val view = LocalView.current
    val coordinates = remember(page) { arrayOfNulls<LayoutCoordinates>(1) }
    val token = remember(page, routeKey) { Any() }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val attached = remember(page, token) { booleanArrayOf(true) }
    DisposableEffect(page, token) {
        attached[0] = true
        onDispose { attached[0] = false }
    }
    // Placement runs on every scroll frame; read the row's geometry only when it is activated.
    return Modifier.onGloballyPositioned { coordinates[0] = it } to {
        if (attached[0]) {
            val measured = coordinates[0]?.takeIf { it.isAttached }
            val visible = measured?.motionBoundsOnScreen(view) ?: Rect.Zero
            val rect = measured?.fullSettingsMorphBounds(view, visible) ?: Rect.Zero
            page.pendingOrigin = rect.takeUnless { visible.isEmpty || it.isEmpty }
            page.pendingEndpoint =
                if (context != null && !rect.isEmpty) {
                    settingsRouteEndpoint(checkNotNull(routeKey), context, rect, visible, direction, density)
                } else {
                    null
                }
            onClick()
        }
    }
}

/** The activating row's outline at [rect], as the route transition starting now will morph from it. */
@Suppress("LongParameterList") // One endpoint; its inputs belong together.
private fun settingsRouteEndpoint(
    destination: Any,
    context: SettingsRowContext,
    rect: Rect,
    visible: Rect,
    direction: LayoutDirection,
    density: Density,
): SettingsRouteEndpoint {
    val shape = context.shapes.shape
    val corners =
        when (val outline = shape.createOutline(rect.size, direction, density)) {
            is Outline.Rounded -> outline.roundRect
            else -> RoundRect(Rect(Offset.Zero, rect.size))
        }
    return SettingsRouteEndpoint(
        destination,
        destination,
        rect,
        corners,
        context.containerColor,
        context.borderColor,
        (shape as? ConnectedRowShape)?.first ?: true,
        (shape as? ConnectedRowShape)?.last ?: true,
        if (context.borderColor.isSpecified) amoledRowSeamColor(context.borderColor) else context.borderColor,
        visibleBounds = visible,
    )
}

/**
 * A caller declares the actual native group; absent outlines never acquire synthetic chrome. [verticalSpan] gives
 * the group's top and bottom relative to the measured node's top, for a lazy list whose rows are not all composed;
 * when it returns null no row is placed and the group is removed from the page. Without it the outline is the
 * measured node. [viewport] is the scroll viewport the outline reports to, the enclosing native viewport by default.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongParameterList", "LongMethod")
internal fun rememberSettingsNativeSurface(
    destination: Any?,
    fill: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    surface: Any = destination ?: Unit,
    shape: Shape = WhiteNoiseListItemDefaults.segmentedShapes(0, 1).shape,
    horizontalInset: Dp = 0.dp,
    registrationToken: Any? = null,
    strokeColor: Color = if (isAmoledSurfaceTheme()) MaterialTheme.colorScheme.outline else Color.Unspecified,
    onMeasured: ((SurfaceMorphCard?) -> Unit)? = null,
    verticalSpan: (() -> Pair<Float, Float>?)? = null,
    viewport: Any? = LocalSettingsNativeViewport.current,
): Pair<Modifier, () -> Boolean> {
    val morph = LocalSettingsCardMorph.current
    val page = morph?.page
    if (shouldSkipNativeSurfaceRegistration(page, strokeColor, onMeasured, viewport)) return Modifier to { false }
    val view = LocalView.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val outline = strokeColor
    val token = registrationToken ?: remember(page, destination, surface) { Any() }
    val identity = LocalSettingsSearchItemKey.current to surface
    val width = with(density) { ceil(1.dp.toPx()) }
    DisposableEffect(page, token, onMeasured) {
        onDispose {
            page?.removeDestination(token)
            onMeasured?.invoke(null)
        }
    }
    val modifier =
        Modifier.onGloballyPositioned { coordinates ->
            // boundsInWindow clips tall content; layout size and local origin retain the true perimeter.
            val clipped = coordinates.motionBoundsOnScreen(view)
            val local = coordinates.localToWindow(Offset.Zero)
            val windowBounds = coordinates.boundsInWindow()
            val offset = clipped.topLeft - windowBounds.topLeft
            val inset = with(density) { horizontalInset.toPx() }
            val measured =
                Rect(
                    local + offset,
                    androidx.compose.ui.geometry
                        .Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()),
                )
            val rect = measured.nativeOutline(inset, verticalSpan)
            if (rect == null) {
                // A lazy list with none of its group's rows placed has no group on screen.
                page?.removeDestination(token)
                return@onGloballyPositioned
            }
            val corners =
                when (val native = shape.createOutline(rect.size, direction, density)) {
                    is Outline.Rounded -> native.roundRect
                    else -> RoundRect(Rect(Offset.Zero, rect.size))
                }
            val endpoint =
                SettingsRouteEndpoint(
                    identity,
                    destination ?: token,
                    rect,
                    corners,
                    fill,
                    outline,
                    true,
                    true,
                    visibleBounds = rect.intersect(clipped),
                    strokeWidth = width,
                    viewportToken = viewport,
                    rtl = direction == androidx.compose.ui.unit.LayoutDirection.Rtl,
                )
            page?.reportDestination(token, endpoint)
            onMeasured?.invoke(endpoint.bubbleCard())
        }
    return modifier to { false }
}

/** The measured outline inset horizontally; a lazy list's [verticalSpan] sets its group's vertical extent. */
private fun Rect.nativeOutline(
    inset: Float,
    verticalSpan: (() -> Pair<Float, Float>?)?,
): Rect? {
    val span = if (verticalSpan == null) 0f to height else verticalSpan()
    return span?.let { (from, to) -> Rect(left + inset, top + from, right - inset, top + to) }
}

/** Skips borderless surface registration when neither AMOLED outlines nor bubble landing cards need it. */
@Composable
private fun shouldSkipNativeSurfaceRegistration(
    page: SettingsPageMorph?,
    strokeColor: Color,
    onMeasured: ((SurfaceMorphCard?) -> Unit)?,
    viewport: Any?,
): Boolean {
    if (page == null && onMeasured == null) return true
    return !isAmoledSurfaceTheme() &&
        !strokeColor.isSpecified &&
        onMeasured == null &&
        !LocalSettingsMeasureBubbleCards.current &&
        viewport != null
}

/** Row reports belong to the existing group instance and carry only native stroke geometry. */
@Composable
internal fun rememberSettingsNativeRow(
    group: Any,
    key: String,
    context: SettingsRowContext,
): Modifier {
    if (!isAmoledSurfaceTheme() && !context.borderColor.isSpecified) return Modifier
    val page = LocalSettingsCardMorph.current?.page ?: return Modifier
    val view = LocalView.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val token = remember(page, group, key) { Any() }
    DisposableEffect(page, group, token) { onDispose { page.removeRow(group, token) } }
    return Modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.fullSettingsMorphBounds(view)
        val shape = context.shapes.shape
        val corners =
            when (val outline = shape.createOutline(bounds.size, direction, density)) {
                is Outline.Rounded -> outline.roundRect
                else -> RoundRect(Rect(Offset.Zero, bounds.size))
            }
        page.reportRow(
            group,
            token,
            SettingsRouteEndpoint(
                token,
                token,
                bounds,
                corners,
                context.containerColor,
                context.borderColor,
                (shape as? ConnectedRowShape)?.first ?: true,
                (shape as? ConnectedRowShape)?.last ?: true,
                if (context.borderColor.isSpecified) amoledRowSeamColor(context.borderColor) else context.borderColor,
                strokeWidth = with(density) { ceil(1.dp.toPx()) },
            ),
        )
    }
}

/** Layout origin and size retain a partially clipped row's actual bottom and seam. */
private fun LayoutCoordinates.fullSettingsMorphBounds(
    view: View,
    clipped: Rect = motionBoundsOnScreen(view),
): Rect {
    val offset = clipped.topLeft - boundsInWindow().topLeft
    return Rect(
        localToWindow(Offset.Zero) + offset,
        androidx.compose.ui.geometry
            .Size(size.width.toFloat(), size.height.toFloat()),
    )
}

internal fun SettingsRouteEndpoint.bubbleCard(): SurfaceMorphCard =
    SurfaceMorphCard(bounds, visibleBounds, corners.topLeftCornerRadius.x, fill, outline, strokeWidth)
