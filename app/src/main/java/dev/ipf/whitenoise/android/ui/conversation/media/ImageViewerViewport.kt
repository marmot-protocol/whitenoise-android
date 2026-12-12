package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.ViewerGestureConsumption
import dev.ipf.whitenoise.android.ui.common.ViewerTransform
import dev.ipf.whitenoise.android.ui.common.applyViewerTransformGesture
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.resetViewerTransform
import dev.ipf.whitenoise.android.ui.common.viewerFitGeometry
import dev.ipf.whitenoise.android.ui.common.viewerOneToOneScale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val VIEWER_PERCENT = 100
private const val VIEWER_ZOOM_OUT_FACTOR = 0.5f

/** Shared image presentation; acquisition, decoded resources and transform lifetime stay with the source. */
@Composable
// Compose naming and one shared viewport keep the complete transform interaction together.
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
internal fun ImageViewerViewport(
    sourceKey: Any,
    imageWidth: Int,
    imageHeight: Int,
    scale: Float,
    offset: Offset,
    onScaleChange: (Float) -> Unit,
    onOffsetChange: (Offset) -> Unit,
    onChromeToggle: () -> Unit,
    onViewportChange: (ViewerViewportGeometry) -> Unit = {},
    imageLayer: @Composable BoxScope.(ViewerViewportGeometry, @Composable () -> Unit) -> Unit =
        { _, preview -> preview() },
    image: @Composable BoxScope.(Modifier) -> Unit,
) {
    // Layout dimensions belong to the viewport instance, independently of the source being displayed.
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val displayTransform =
        applyViewerTransformGesture(
            ViewerTransform(scale, offset),
            1f,
            Offset.Zero,
            viewportSize.width.toFloat(),
            viewportSize.height.toFloat(),
            imageWidth,
            imageHeight,
            maxScale = IMAGE_VIEWER_MAX_SCALE,
        )
    val geometry =
        ViewerViewportGeometry(
            viewportSize.width,
            viewportSize.height,
            imageWidth,
            imageHeight,
            displayTransform.scale,
            displayTransform.offset,
        )
    SideEffect { onViewportChange(geometry) }
    // Pointer coroutines survive recomposition; read current geometry and callbacks during every gesture.
    val latestScale by rememberUpdatedState(displayTransform.scale)
    val latestOffset by rememberUpdatedState(displayTransform.offset)
    val latestWidth by rememberUpdatedState(imageWidth)
    val latestHeight by rememberUpdatedState(imageHeight)
    val latestOnScaleChange by rememberUpdatedState(onScaleChange)
    val latestOnOffsetChange by rememberUpdatedState(onOffsetChange)
    val latestOnChromeToggle by rememberUpdatedState(onChromeToggle)
    val latestAnimationsEnabled by rememberUpdatedState(rememberSystemAnimationsEnabled())
    val scope = rememberCoroutineScope()
    val zoomAnimator = remember(scope, sourceKey) { ImageViewerZoomAnimator(scope) }
    DisposableEffect(zoomAnimator) { onDispose { zoomAnimator.cancel() } }

    /** Commits [next] through the hoisted scale and offset callbacks. */
    fun commitTransform(next: ViewerTransform) {
        latestOnScaleChange(next.scale)
        latestOnOffsetChange(next.offset)
    }

    /** Applies bounded zoom around a viewport point, animating double-taps unless reduced motion is active. */
    fun applyZoom(
        factor: Float,
        centroid: Offset? = null,
        animate: Boolean = false,
    ) {
        val start = ViewerTransform(latestScale, latestOffset)
        val next =
            applyViewerTransformGesture(
                start,
                factor,
                Offset.Zero,
                viewportSize.width.toFloat(),
                viewportSize.height.toFloat(),
                latestWidth,
                latestHeight,
                maxScale = IMAGE_VIEWER_MAX_SCALE,
                centroid = centroid ?: Offset(viewportSize.width / 2f, viewportSize.height / 2f),
            )
        if (animate) {
            zoomAnimator.animate(
                start,
                next,
                viewportSize,
                latestWidth,
                latestHeight,
                latestAnimationsEnabled,
                ::commitTransform,
            )
        } else {
            zoomAnimator.cancel()
            commitTransform(next)
        }
    }
    LaunchedEffect(viewportSize, imageWidth, imageHeight) {
        if (viewportSize.width > 0 && viewportSize.height > 0) applyZoom(1f)
    }
    val zoomState =
        stringResource(
            R.string.media_viewer_image_scale,
            (displayTransform.scale * VIEWER_PERCENT).roundToInt(),
        )
    val customActions =
        viewerAccessibilityActions(
            chromeLabel = stringResource(R.string.media_viewer_toggle_controls),
            zoomLabel = stringResource(R.string.media_viewer_zoom_image),
            zoomOutLabel = stringResource(R.string.media_viewer_zoom_out),
            oneToOneLabel = stringResource(R.string.media_viewer_actual_size),
            resetLabel = stringResource(R.string.media_viewer_fit_image),
            onChromeToggle = { latestOnChromeToggle() },
            onZoom = { applyZoom(it) },
            onOneToOne = {
                val desired =
                    viewerOneToOneScale(
                        viewportSize.width.toFloat(),
                        viewportSize.height.toFloat(),
                        latestWidth,
                        latestHeight,
                        IMAGE_VIEWER_MAX_SCALE,
                    )
                applyZoom(desired / latestScale)
            },
            onReset = {
                zoomAnimator.cancel()
                commitTransform(resetViewerTransform())
            },
        )
    val imageModifier =
        Modifier
            .fillMaxSize()
            .viewerTransformGesture(
                sourceKey = sourceKey,
                zoomAnimator = zoomAnimator,
                readTransform = { ViewerTransform(latestScale, latestOffset) },
                readImageSize = { IntSize(latestWidth, latestHeight) },
                onScaleChange = { latestOnScaleChange(it) },
                onOffsetChange = { latestOnOffsetChange(it) },
            ).graphicsLayer {
                scaleX = latestScale
                scaleY = latestScale
                translationX = latestOffset.x
                translationY = latestOffset.y
            }.layout { measurable, constraints ->
                // The sampled bitmap's rounded dimensions do not define the original image's aspect ratio.
                // Subpixel fit dimensions stay fractional even when Compose must measure at least one pixel.
                val fit =
                    viewerFitGeometry(
                        constraints.maxWidth.toFloat(),
                        constraints.maxHeight.toFloat(),
                        imageWidth,
                        imageHeight,
                    )
                val measuredWidth = ceil(fit.baseWidth).toInt().coerceAtLeast(1)
                val measuredHeight = ceil(fit.baseHeight).toInt().coerceAtLeast(1)
                val content = measurable.measure(Constraints.fixed(measuredWidth, measuredHeight))
                val left = (constraints.maxWidth - fit.baseWidth) / 2f
                val top = (constraints.maxHeight - fit.baseHeight) / 2f
                val x = left.toInt()
                val y = top.toInt()
                layout(constraints.maxWidth, constraints.maxHeight) {
                    content.placeWithLayer(x, y) {
                        transformOrigin = TransformOrigin(0f, 0f)
                        translationX = left - x
                        translationY = top - y
                        scaleX = fit.baseWidth / measuredWidth
                        scaleY = fit.baseHeight / measuredHeight
                    }
                }
            }
    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { viewportSize = it }
            .viewerTapGestureModifier(sourceKey, { latestOnChromeToggle() }) { position ->
                applyZoom(2f, position, animate = true)
            }.semantics {
                stateDescription = zoomState
                this.customActions = customActions
            }.testTag(MEDIA_VIEWER_PAGE_GESTURE_TAG),
    ) {
        imageLayer(geometry) { image(imageModifier) }
    }
}

/** Owns the in-flight double-tap zoom animation so pinch, pan, or page replacement can interrupt immediately. */
private class ImageViewerZoomAnimator(
    private val scope: CoroutineScope,
) {
    private var job: Job? = null

    /** Cancels any in-flight double-tap zoom animation immediately. */
    fun cancel() {
        job?.cancel()
        job = null
    }

    /** Animates smoothly from [start] to [target], snapping directly when reduced motion is active. */
    @Suppress("LongParameterList")
    fun animate(
        start: ViewerTransform,
        target: ViewerTransform,
        viewport: IntSize,
        imageWidth: Int,
        imageHeight: Int,
        animationsEnabled: Boolean,
        onTransform: (ViewerTransform) -> Unit,
    ) {
        cancel()
        if (!animationsEnabled || start == target) {
            onTransform(target)
            return
        }
        job =
            scope.launch {
                val progress = Animatable(0f)
                progress.animateTo(1f, tween(APP_MOTION_OPEN_MILLIS, easing = AppMotionOpenEasing)) {
                    onTransform(
                        interpolateViewerTransform(
                            start = start,
                            target = target,
                            fraction = value,
                            viewportWidth = viewport.width.toFloat(),
                            viewportHeight = viewport.height.toFloat(),
                            imageWidth = imageWidth,
                            imageHeight = imageHeight,
                        ),
                    )
                }
            }
    }
}

/**
 * Interpolates a double-tap zoom between [start] and [target] while keeping the tapped focal point
 * stationary and clamping every intermediate frame inside the image's valid pan bounds.
 */
@Suppress("LongParameterList")
internal fun interpolateViewerTransform(
    start: ViewerTransform,
    target: ViewerTransform,
    fraction: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    imageWidth: Int,
    imageHeight: Int,
    maxScale: Float = IMAGE_VIEWER_MAX_SCALE,
): ViewerTransform {
    val t = fraction.coerceIn(0f, 1f)
    return when {
        t <= 0f -> start
        t >= 1f -> target
        else -> {
            val scale = start.scale + (target.scale - start.scale) * t
            val offset =
                Offset(
                    start.offset.x + (target.offset.x - start.offset.x) * t,
                    start.offset.y + (target.offset.y - start.offset.y) * t,
                )
            applyViewerTransformGesture(
                current = ViewerTransform(scale, offset),
                zoomFactor = 1f,
                panDelta = Offset.Zero,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                maxScale = maxScale,
            )
        }
    }
}

/** Builds the custom accessibility actions for toggling viewer chrome and adjusting zoom. */
@Suppress("LongParameterList")
private fun viewerAccessibilityActions(
    chromeLabel: String,
    zoomLabel: String,
    zoomOutLabel: String,
    oneToOneLabel: String,
    resetLabel: String,
    onChromeToggle: () -> Unit,
    onZoom: (Float) -> Unit,
    onOneToOne: () -> Unit,
    onReset: () -> Unit,
): List<CustomAccessibilityAction> =
    listOf(
        CustomAccessibilityAction(chromeLabel) {
            onChromeToggle()
            true
        },
        CustomAccessibilityAction(zoomLabel) {
            onZoom(2f)
            true
        },
        CustomAccessibilityAction(zoomOutLabel) {
            onZoom(VIEWER_ZOOM_OUT_FACTOR)
            true
        },
        CustomAccessibilityAction(oneToOneLabel) {
            onOneToOne()
            true
        },
        CustomAccessibilityAction(resetLabel) {
            onReset()
            true
        },
    )

/** Handles pinch and zoomed pan, interrupting any active double-tap animation on the first transform sample. */
@Suppress("LongParameterList")
private fun Modifier.viewerTransformGesture(
    sourceKey: Any,
    zoomAnimator: ImageViewerZoomAnimator,
    readTransform: () -> ViewerTransform,
    readImageSize: () -> IntSize,
    onScaleChange: (Float) -> Unit,
    onOffsetChange: (Offset) -> Unit,
): Modifier =
    pointerInput(sourceKey) {
        awaitEachGesture {
            val consumption = ViewerGestureConsumption(viewConfiguration.touchSlop)
            var accumulated: ViewerTransform? = null
            do {
                val event = awaitPointerEvent()
                val pressedCount = event.changes.count { it.pressed }
                if (pressedCount == 0) break
                val probeScale = accumulated?.scale ?: readTransform().scale
                if (event.hasViewerTransformSample(pressedCount, probeScale)) {
                    zoomAnimator.cancel()
                    // Read the owner on the first active transform sample, then accumulate without recomposing.
                    val current = accumulated ?: readTransform()
                    val imageSize = readImageSize()
                    val pan = event.calculatePan()
                    val next =
                        applyViewerTransformGesture(
                            current = current,
                            zoomFactor = event.calculateZoom(),
                            panDelta = pan,
                            viewportWidth = size.width.toFloat(),
                            viewportHeight = size.height.toFloat(),
                            imageWidth = imageSize.width,
                            imageHeight = imageSize.height,
                            maxScale = IMAGE_VIEWER_MAX_SCALE,
                            centroid = event.calculateCentroid(useCurrent = false),
                        )
                    accumulated = next
                    if (next.scale != current.scale) onScaleChange(next.scale)
                    if (next.offset != current.offset) onOffsetChange(next.offset)
                    consumption.consumeIfNeeded(event, pressedCount, pan)
                }
            } while (true)
        }
    }

/** A new down has no previous centroid; transform only shared samples from a pinch or zoomed pan. */
private fun PointerEvent.hasViewerTransformSample(
    pressedCount: Int,
    scale: Float,
): Boolean = changes.any { it.pressed && it.previousPressed } && (pressedCount >= 2 || scale > 1f)
