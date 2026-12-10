@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

internal const val COMPOSER_EDIT_MOTION_MILLIS = 300
internal const val COMPOSER_EDIT_OVERLAY_TAG = "composer-edit-motion-overlay"
private const val EDIT_HANDOFF_SCRIM_ALPHA = 0.88f
private const val EDIT_SHELL_FADE_START = 0.72f
private const val EDIT_SHELL_FADE_INTERVAL = 0.28f
private const val EDIT_TEXT_REFLOW_BLEND_START = 0.65f
private const val EDIT_TEXT_REFLOW_BLEND_INTERVAL = 0.35f
private const val MAX_SCALED_EDIT_MOTION_MILLIS = 10_000L
private const val EDIT_MOTION_DEADLINE_BUFFER_MILLIS = 120L

internal val LocalComposerEditMotion = staticCompositionLocalOf<ComposerEditMotion?> { null }
internal val LocalComposerEditPreviewCapture = staticCompositionLocalOf<ComposerEditPreviewCapture?> { null }

/** Optional geometry-only draw observer for tests; never exposes message text or identity. */
internal val LocalComposerEditGeometryObserver =
    staticCompositionLocalOf<((ComposerEditFlightGeometry) -> Unit)?> { null }

/**
 * Plain mutable holder updated from focused-preview layout callbacks without creating snapshot
 * subscriptions or triggering recompositions.
 */
internal class ComposerEditPreviewCapture {
    var frameBoundsOnScreen: Rect? = null
    var textBoundsOnScreen: Rect? = null
    var textLayout: TextLayoutResult? = null
    var fill: Color = Color.Transparent
    var contentColor: Color = Color.Unspecified
    var borderColor: Color = Color.Transparent
    var strokeWidthPx: Float = 0f
    var cornerRadiusPx: Float = 0f
}

/** Presentation-only snapshot captured on Edit tap; lives for at most one flight. */
internal data class ComposerEditSource(
    val messageIdHex: String,
    val text: String,
    val layout: TextLayoutResult,
    val frameBoundsOnScreen: Rect,
    val textBoundsOnScreen: Rect,
    val fill: Color,
    val contentColor: Color,
    val borderColor: Color,
    val strokeWidthPx: Float,
    val cornerRadiusPx: Float,
    val paragraphDirection: ResolvedTextDirection,
)

internal data class ComposerEditFlight(
    val source: ComposerEditSource,
    var scrimColor: Color = Color.Transparent,
    var scrimPresence: State<Float>? = null,
)

internal data class ComposerEditFlightGeometry(
    val progress: Float,
    val bounds: Rect,
    val textTarget: Rect,
    val fill: Color,
    val shellAlpha: Float,
)

/**
 * Owns the single continuous flight from a lifted message bubble into the composer when editing.
 * Tracks live composer surface and editor coordinates on every draw frame so the bubble homes
 * smoothly onto the composer as it expands and rises with the soft keyboard, with zero per-frame
 * recompositions.
 */
internal class ComposerEditMotion {
    var flight: ComposerEditFlight? by mutableStateOf(null)
        private set

    private var motionEnabled by mutableStateOf(false)

    var enabled: Boolean
        get() = motionEnabled
        set(eligible) {
            if (motionEnabled && !eligible) clear()
            motionEnabled = eligible
        }

    /** True while the traveling copy owns the message text so the native editor avoids a duplicate layer. */
    val hidesEditorText: Boolean get() = flight != null

    var lastRenderedGeometry: ComposerEditFlightGeometry? = null
        private set

    fun start(source: ComposerEditSource): Boolean {
        if (!enabled || source.frameBoundsOnScreen.isEmpty || source.textBoundsOnScreen.isEmpty) return false
        lastRenderedGeometry = null
        flight = ComposerEditFlight(source = source)
        return true
    }

    /** Transfers the popup's fading scrim behind the flying bubble so brightness stays continuous. */
    fun attachHandoffScrim(
        color: Color,
        presence: State<Float>,
    ) {
        flight?.let {
            it.scrimColor = color
            it.scrimPresence = presence
        }
    }

    fun clear() {
        lastRenderedGeometry = null
        flight = null
    }

    fun dispose() {
        enabled = false
        clear()
    }

    @Composable
    fun DrawFlight(sendMotion: ComposerSendMotion) {
        val active = flight
        if (active == null || !enabled) return
        val progress = remember(active) { Animatable(0f) }
        val fallbackDestTextColor = MaterialTheme.colorScheme.onSurface
        val geometryObserver = LocalComposerEditGeometryObserver.current
        var canvasCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val targetCache = remember(active) { EditDestinationCache() }
        LaunchedEffect(active) {
            try {
                runEditFlight(progress)
            } finally {
                if (flight === active) clear()
            }
        }
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag(COMPOSER_EDIT_OVERLAY_TAG)
                .onGloballyPositioned { canvasCoordinates = it },
        ) {
            drawEditFlightFrame(
                active = active,
                sendMotion = sendMotion,
                canvasCoordinates = canvasCoordinates,
                progress = progress.value.coerceIn(0f, 1f),
                fallbackDestTextColor = fallbackDestTextColor,
                targetCache = targetCache,
                geometryObserver = geometryObserver,
            )
        }
    }

    private fun DrawScope.drawEditFlightFrame(
        active: ComposerEditFlight,
        sendMotion: ComposerSendMotion,
        canvasCoordinates: LayoutCoordinates?,
        progress: Float,
        fallbackDestTextColor: Color,
        targetCache: EditDestinationCache,
        geometryObserver: ((ComposerEditFlightGeometry) -> Unit)?,
    ) {
        val canvasOrigin = canvasCoordinates?.takeIf { it.isAttached }?.positionOnScreen() ?: return
        if (!canvasOrigin.x.isFinite() || !canvasOrigin.y.isFinite()) return

        val scrimAlpha = ((active.scrimPresence?.value ?: 0f) * EDIT_HANDOFF_SCRIM_ALPHA).coerceIn(0f, 1f)
        if (scrimAlpha > 0f) {
            drawRect(active.scrimColor, alpha = scrimAlpha)
        }

        val source = active.source
        val destSurface = sendMotion.sourceSurface?.screenBounds() ?: targetCache.surface ?: source.frameBoundsOnScreen
        val destEditor = sendMotion.sourceEditor?.screenBounds() ?: targetCache.editor ?: destSurface
        targetCache.surface = destSurface
        targetCache.editor = destEditor

        val bounds = lerp(source.frameBoundsOnScreen, destSurface, progress)
        val topRadius = mixFloat(source.cornerRadiusPx, sendMotion.sourceTopRadius, progress)
        val bottomRadius = mixFloat(source.cornerRadiusPx, sendMotion.sourceBottomRadius, progress)
        val fill = androidx.compose.ui.graphics.lerp(source.fill, sendMotion.sourceFill, progress)
        val shellAlpha =
            1f - ((progress - EDIT_SHELL_FADE_START) / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
        val geometry = ComposerEditFlightGeometry(progress, bounds, destEditor, fill, shellAlpha)
        lastRenderedGeometry = geometry

        val outline =
            RoundRect(
                rect = bounds,
                topLeft = CornerRadius(topRadius, topRadius),
                topRight = CornerRadius(topRadius, topRadius),
                bottomRight = CornerRadius(bottomRadius, bottomRadius),
                bottomLeft = CornerRadius(bottomRadius, bottomRadius),
            )
        val path = Path().apply { addRoundRect(outline) }
        val destinationLayout =
            sendMotion.sourceLayout?.takeIf { it.layoutInput.text.text == source.text }
        translate(-canvasOrigin.x, -canvasOrigin.y) {
            if (shellAlpha > 0f) {
                drawPath(path, fill, alpha = shellAlpha)
                drawEditBorder(
                    outline = outline,
                    source = source,
                    progress = progress,
                    destinationBorder = sendMotion.sourceBorder,
                    destinationStrokeWidth = sendMotion.sourceStrokeWidth,
                    alpha = shellAlpha,
                )
            }
            clipPath(path) {
                drawEditText(
                    source = source,
                    destinationLayout = destinationLayout,
                    destEditor = destEditor,
                    progress = progress,
                    fill = fill,
                    fallbackDestTextColor = fallbackDestTextColor,
                )
            }
            geometryObserver?.invoke(geometry)
        }
    }
}

private class EditDestinationCache {
    var surface: Rect? = null
    var editor: Rect? = null
}

/**
 * Wraps [ComposerSendMotionHost] to also host [ComposerEditMotion] at the same overlay level
 * (above the conversation backdrop blur) without growing `ConversationScreen.kt`.
 */
@Composable
internal fun ComposerMotionHost(
    motion: ComposerSendMotion,
    editingMessageId: String?,
    motionEnabled: Boolean = rememberConversationMotionEnabled(),
    settingsMotion: ConversationSettingsMotion? = null,
    content: @Composable () -> Unit,
) {
    val editMotion = remember { ComposerEditMotion() }
    editMotion.enabled = motionEnabled
    DisposableEffect(editMotion) { onDispose { editMotion.dispose() } }
    LaunchedEffect(editingMessageId) {
        val activeId = editMotion.flight?.source?.messageIdHex
        if (activeId != null && editingMessageId != activeId) {
            editMotion.clear()
        }
    }
    ComposerSendMotionHost(motion, motionEnabled, settingsMotion) {
        CompositionLocalProvider(LocalComposerEditMotion provides editMotion) {
            content()
            editMotion.DrawFlight(motion)
        }
    }
}

internal fun resolveEditParagraphDirection(layout: TextLayoutResult): ResolvedTextDirection {
    if (layout.lineCount == 0) return ResolvedTextDirection.Ltr
    return layout.getParagraphDirection(0)
}

private suspend fun runEditFlight(progress: Animatable<Float, AnimationVector1D>) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledMillis = COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale
    if (!scale.isFinite() || scale < 0f || scaledMillis > MAX_SCALED_EDIT_MOTION_MILLIS) return
    val deadline = ceil(scaledMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
    withTimeoutOrNull(deadline) {
        progress.animateTo(1f, tween(COMPOSER_EDIT_MOTION_MILLIS, easing = FastOutSlowInEasing))
    }
}

private fun LayoutCoordinates.screenBounds(): Rect? {
    if (!isAttached || size.width <= 0 || size.height <= 0) return null
    val origin = positionOnScreen()
    if (!origin.x.isFinite() || !origin.y.isFinite()) return null
    return Rect(origin, size.toSize())
}

private fun mixFloat(
    from: Float,
    to: Float,
    progress: Float,
): Float = from + (to - from) * progress

private fun DrawScope.drawEditBorder(
    outline: RoundRect,
    source: ComposerEditSource,
    progress: Float,
    destinationBorder: Color,
    destinationStrokeWidth: Float,
    alpha: Float,
) {
    val strokeWidth = mixFloat(source.strokeWidthPx, destinationStrokeWidth, progress)
    if (strokeWidth <= 0f) return
    val inset = strokeWidth / 2f

    fun insetCorner(corner: CornerRadius) =
        CornerRadius(
            (corner.x - inset).coerceAtLeast(0f),
            (corner.y - inset).coerceAtLeast(0f),
        )

    val borderPath =
        Path().apply {
            addRoundRect(
                RoundRect(
                    rect = Rect(outline.left, outline.top, outline.right, outline.bottom).deflate(inset),
                    topLeft = insetCorner(outline.topLeftCornerRadius),
                    topRight = insetCorner(outline.topRightCornerRadius),
                    bottomRight = insetCorner(outline.bottomRightCornerRadius),
                    bottomLeft = insetCorner(outline.bottomLeftCornerRadius),
                ),
            )
        }
    drawPath(
        path = borderPath,
        color = androidx.compose.ui.graphics.lerp(source.borderColor, destinationBorder, progress),
        alpha = alpha,
        style = Stroke(strokeWidth),
    )
}

private fun DrawScope.drawEditText(
    source: ComposerEditSource,
    destinationLayout: TextLayoutResult?,
    destEditor: Rect,
    progress: Float,
    fill: Color,
    fallbackDestTextColor: Color,
) {
    val rightAnchored = source.paragraphDirection == ResolvedTextDirection.Rtl
    val anchorX =
        if (rightAnchored) {
            mixFloat(source.textBoundsOnScreen.right, destEditor.right, progress)
        } else {
            mixFloat(source.textBoundsOnScreen.left, destEditor.left, progress)
        }
    val textY = mixFloat(source.textBoundsOnScreen.top, destEditor.top, progress)
    val sourceColor = source.layout.layoutInput.style.color.takeOrElse { source.contentColor }
    val targetLayout = destinationLayout ?: source.layout
    val targetColor = targetLayout.layoutInput.style.color.takeOrElse { fallbackDestTextColor }
    val foreground = composerMotionForeground(sourceColor, targetColor, fill)
    val sourceOrigin = Offset(anchorX - if (rightAnchored) source.layout.size.width else 0, textY)
    val sameWrapping =
        destinationLayout == null ||
            (
                destinationLayout.layoutInput.text.text == source.layout.layoutInput.text.text &&
                    destinationLayout.lineCount == source.layout.lineCount &&
                    destinationLayout.size == source.layout.size
            )
    if (sameWrapping) {
        drawText(source.layout, color = foreground, topLeft = sourceOrigin)
        return
    }
    val targetOrigin = Offset(anchorX - if (rightAnchored) targetLayout.size.width else 0, textY)
    val blend = ((progress - EDIT_TEXT_REFLOW_BLEND_START) / EDIT_TEXT_REFLOW_BLEND_INTERVAL).coerceIn(0f, 1f)
    if (blend < 1f) drawText(source.layout, color = foreground, topLeft = sourceOrigin, alpha = 1f - blend)
    if (blend > 0f) drawText(targetLayout, color = foreground, topLeft = targetOrigin, alpha = blend)
}
