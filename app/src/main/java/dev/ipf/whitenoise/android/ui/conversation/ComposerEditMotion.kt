@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation

import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageBackdrop
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalFocusedMessageBackdrop
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.util.lerp as lerpFloat

internal const val COMPOSER_EDIT_MOTION_MILLIS = 260
internal const val COMPOSER_EDIT_OVERLAY_TAG = "composer-edit-motion-overlay"
private val EditFlightEasing = FastOutSlowInEasing
private const val LATE_IME_BLEND_MIN_SPAN = 0.05f
internal const val EDIT_HANDOFF_SCRIM_ALPHA = 0.88f
private const val EDIT_COMPOSER_REVEAL_START = 0.62f
private const val EDIT_COMPOSER_REVEAL_SPAN = 0.34f
private const val EDIT_SHELL_FADE_START = 0.76f
private const val EDIT_SHELL_FADE_INTERVAL = 0.24f
private const val EDIT_SOURCE_TEXT_FADE_START = 0.20f
private const val EDIT_SOURCE_TEXT_FADE_INTERVAL = 0.34f
private const val EDIT_TARGET_TEXT_FADE_START = 0.38f
private const val EDIT_TARGET_TEXT_FADE_INTERVAL = 0.34f
private const val MAX_SCALED_EDIT_MOTION_MILLIS = 10_000L
private const val EDIT_MOTION_DEADLINE_BUFFER_MILLIS = 320L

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

internal class ComposerEditFlight(
    val source: ComposerEditSource,
    initialScrimColor: Color = Color.Transparent,
) {
    var scrimColor by mutableStateOf(initialScrimColor)
}

internal data class ComposerEditFlightGeometry(
    val progress: Float,
    val bounds: Rect,
    val textTarget: Rect,
    val fill: Color,
    val shellAlpha: Float,
    val scrimAlpha: Float = 0f,
)

/**
 * Owns the single unified motion from a lifted message bubble into the rising composer pill when
 * editing. Keeps the backdrop scrim, blur, and hidden composer pill seamless while the soft keyboard
 * wakes, then clears the scrim and morphs the bubble and text into the rising composer in one wave.
 */
internal class ComposerEditMotion {
    var flight: ComposerEditFlight? by mutableStateOf(null)
        private set

    private var motionEnabled by mutableStateOf(false)
    private var progressState by mutableStateOf<State<Float>?>(null)

    /** Pre-scroll visible editor viewport coordinates for clipping long landing drafts cleanly. */
    internal var editorViewport: LayoutCoordinates? = null

    /** Last observed docked keyboard bottom inset (px) so subsequent edits project cleanly on Frame 0. */
    internal var lastObservedImeBottomPx: Int = 0

    /** Tests without a software IME can disable predicted soft-keyboard lift projection. */
    internal var waitForImeRise: Boolean = true

    var enabled: Boolean
        get() = motionEnabled
        set(eligible) {
            if (motionEnabled && !eligible) clear()
            motionEnabled = eligible
        }

    /** True while the traveling copy owns the message text so the native editor avoids a duplicate layer. */
    val hidesEditorText: Boolean get() = flight != null

    /**
     * Draw-layer alpha for the real composer pill while the message bubble morphs into its bounds,
     * preventing an empty composer rectangle from appearing before the bubble arrives.
     */
    val composerSurfaceAlpha: Float
        get() {
            if (flight == null) return 1f
            val p = progressState?.value ?: 0f
            return ((p - EDIT_COMPOSER_REVEAL_START) / EDIT_COMPOSER_REVEAL_SPAN).coerceIn(0f, 1f)
        }

    var lastRenderedGeometry: ComposerEditFlightGeometry? = null
        private set

    fun start(source: ComposerEditSource): Boolean {
        if (!enabled || source.frameBoundsOnScreen.isEmpty || source.textBoundsOnScreen.isEmpty) return false
        lastRenderedGeometry = null
        progressState = null
        flight = ComposerEditFlight(source = source)
        return true
    }

    /** Transfers the popup's backdrop scrim behind the flying bubble so brightness stays continuous. */
    fun attachHandoffScrim(color: Color) {
        flight?.scrimColor = color
    }

    /** Reveals the native editor immediately if the user edits the draft before the flight finishes. */
    fun onUserDraftChanged() {
        if (flight != null) clear()
    }

    fun clear() {
        lastRenderedGeometry = null
        progressState = null
        flight = null
    }

    fun dispose() {
        enabled = false
        clear()
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun DrawFlight(
        sendMotion: ComposerSendMotion,
        presentedImeBottom: (() -> Int)? = null,
    ) {
        val active = flight
        val density = LocalDensity.current
        val imeInsets = WindowInsets.ime
        val imeTargetInsets = WindowInsets.imeAnimationTarget
        val navInsets = WindowInsets.navigationBars
        val hardwareKeyboard = LocalConfiguration.current.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        if (active == null || !enabled) {
            val observedBottom = maxOf(imeInsets.getBottom(density), imeTargetInsets.getBottom(density))
            if (observedBottom > navInsets.getBottom(density)) lastObservedImeBottomPx = observedBottom
            return
        }
        val progress = remember(active) { Animatable(0f) }
        leaseFlightBackdrop(active, progress)
        launchFlightAnimation(active, progress)
        val fallbackDestTextColor = MaterialTheme.colorScheme.onSurface
        val geometryObserver = LocalComposerEditGeometryObserver.current
        var canvasCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val targetCache = remember(active) { EditDestinationCache() }
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag(COMPOSER_EDIT_OVERLAY_TAG)
                .onGloballyPositioned { canvasCoordinates = it },
        ) {
            val p = progress.value.coerceIn(0f, 1f)
            val imeBottom = imeInsets.getBottom(density)
            val imeTargetBottom = imeTargetInsets.getBottom(density)
            val navBottom = navInsets.getBottom(density)
            val observedBottom = maxOf(imeBottom, imeTargetBottom)
            if (observedBottom > navBottom) lastObservedImeBottomPx = observedBottom
            val predictedTarget =
                if (waitForImeRise && !hardwareKeyboard) {
                    maxOf(observedBottom, lastObservedImeBottomPx)
                } else {
                    observedBottom
                }
            val rawLift =
                unappliedEditImeLiftPx(imeBottom, predictedTarget, navBottom, presentedImeBottom?.invoke() ?: 0)
            drawEditFlightFrame(
                active = active,
                sendMotion = sendMotion,
                editorViewport = editorViewport,
                canvasCoordinates = canvasCoordinates,
                progress = p,
                remainingImeLiftPx = targetCache.smoothImeLift(rawLift, p),
                fallbackDestTextColor = fallbackDestTextColor,
                targetCache = targetCache,
                geometryObserver = geometryObserver,
            )
        }
    }

    @Composable
    private fun launchFlightAnimation(
        active: ComposerEditFlight,
        progress: Animatable<Float, AnimationVector1D>,
    ) {
        LaunchedEffect(active) {
            try {
                runEditFlight(progress)
            } finally {
                if (flight === active) clear()
            }
        }
    }

    @Composable
    private fun leaseFlightBackdrop(
        active: ComposerEditFlight,
        progress: Animatable<Float, AnimationVector1D>,
    ) {
        val backdrop = LocalFocusedMessageBackdrop.current
        val backdropPresence = remember(active, progress) { derivedStateOf { (1f - progress.value).coerceIn(0f, 1f) } }
        val hasScrim = active.scrimColor.alpha > 0f
        DisposableEffect(active, progress, backdrop, hasScrim) {
            progressState = progress.asState()
            if (backdrop != null && hasScrim) backdrop.owner = backdropPresence
            onDispose {
                if (progressState == progress.asState()) progressState = null
                if (backdrop?.owner === backdropPresence) backdrop.owner = null
            }
        }
    }

    @Suppress("LongParameterList")
    private fun DrawScope.drawEditFlightFrame(
        active: ComposerEditFlight,
        sendMotion: ComposerSendMotion,
        editorViewport: LayoutCoordinates?,
        canvasCoordinates: LayoutCoordinates?,
        progress: Float,
        remainingImeLiftPx: Float,
        fallbackDestTextColor: Color,
        targetCache: EditDestinationCache,
        geometryObserver: ((ComposerEditFlightGeometry) -> Unit)?,
    ) {
        val canvasOrigin = canvasCoordinates?.canvasScreenOrigin() ?: return
        val drawnScrimAlpha =
            if (active.scrimColor.alpha > 0f) ((1f - progress) * EDIT_HANDOFF_SCRIM_ALPHA).coerceIn(0f, 1f) else 0f
        if (drawnScrimAlpha > 0f) drawRect(active.scrimColor, alpha = drawnScrimAlpha)

        val source = active.source
        val resolved = targetCache.resolve(sendMotion, editorViewport, source, remainingImeLiftPx)
        val bounds = lerp(source.frameBoundsOnScreen, resolved.surface, progress)
        val topRadius = lerpFloat(source.cornerRadiusPx, sendMotion.sourceTopRadius, progress)
        val bottomRadius = lerpFloat(source.cornerRadiusPx, sendMotion.sourceBottomRadius, progress)
        val fill = lerpColor(source.fill, sendMotion.sourceFill, progress)
        val shellAlpha =
            1f - ((progress - EDIT_SHELL_FADE_START) / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
        val geometry = ComposerEditFlightGeometry(progress, bounds, resolved.editor, fill, shellAlpha, drawnScrimAlpha)
        lastRenderedGeometry = geometry

        val (outline, path) = targetCache.buildShell(bounds, topRadius, bottomRadius)
        val destLayout = sendMotion.sourceLayout?.takeIf { it.layoutInput.text.text == source.text }
        val keepSingleLayout = targetCache.matchesWrapping(source.layout, destLayout)
        val textClip = lerp(source.frameBoundsOnScreen, resolved.viewport, progress)
        val textColor = fallbackDestTextColor
        translate(-canvasOrigin.x, -canvasOrigin.y) {
            if (shellAlpha > 0f) {
                drawPath(path, fill, alpha = shellAlpha)
                drawEditBorder(outline, targetCache.borderPath, source, sendMotion, progress, shellAlpha)
            }
            clipPath(path) {
                clipRect(textClip.left, textClip.top, textClip.right, textClip.bottom) {
                    drawEditText(source, destLayout, keepSingleLayout, resolved.editor, progress, fill, textColor)
                }
            }
            geometryObserver?.invoke(geometry)
        }
    }
}

private data class ResolvedEditTargets(
    val surface: Rect,
    val editor: Rect,
    val viewport: Rect,
)

private class EditDestinationCache {
    var surface: Rect? = null
    var editor: Rect? = null
    var viewport: Rect? = null
    val shellPath = Path()
    val borderPath = Path()
    private var cachedDestLayout: TextLayoutResult? = null
    private var cachedSameWrap = true
    private var observedInitialLift = false
    private var hadInitialLift = false
    private var lateLiftStartProgress: Float? = null

    fun smoothImeLift(
        rawLiftPx: Float,
        progress: Float,
    ): Float {
        if (!observedInitialLift) {
            observedInitialLift = true
            hadInitialLift = rawLiftPx > 0f
        }
        if (hadInitialLift || rawLiftPx <= 0f) return rawLiftPx
        val start = lateLiftStartProgress ?: progress.also { lateLiftStartProgress = it }
        return blendLateEditImeLiftPx(rawLiftPx, progress, start)
    }

    fun buildShell(
        bounds: Rect,
        topRadius: Float,
        bottomRadius: Float,
    ): Pair<RoundRect, Path> {
        val top = CornerRadius(topRadius)
        val bottom = CornerRadius(bottomRadius)
        val outline = RoundRect(bounds, top, top, bottom, bottom)
        shellPath.rewind()
        shellPath.addRoundRect(outline)
        return outline to shellPath
    }

    fun resolve(
        sendMotion: ComposerSendMotion,
        editorViewport: LayoutCoordinates?,
        source: ComposerEditSource,
        remainingImeLiftPx: Float,
    ): ResolvedEditTargets {
        val destSurface =
            sendMotion.sourceSurface?.screenBounds()?.translate(0f, -remainingImeLiftPx)
                ?: surface ?: source.frameBoundsOnScreen
        val destEditor =
            sendMotion.sourceEditor?.screenBounds()?.translate(0f, -remainingImeLiftPx) ?: editor ?: destSurface
        val destViewport =
            editorViewport?.screenBounds()?.translate(0f, -remainingImeLiftPx) ?: viewport ?: destEditor
        surface = destSurface
        editor = destEditor
        viewport = destViewport
        return ResolvedEditTargets(destSurface, destEditor, destViewport)
    }

    fun matchesWrapping(
        source: TextLayoutResult,
        destination: TextLayoutResult?,
    ): Boolean {
        if (destination === cachedDestLayout) return cachedSameWrap
        cachedDestLayout = destination
        cachedSameWrap = sameLineWrapping(source, destination)
        return cachedSameWrap
    }
}

/**
 * Computes only the keyboard lift not yet applied to the scaffold, preventing double projection
 * when the conversation already holds the previous keyboard inset behind the long-press menu.
 */
internal fun unappliedEditImeLiftPx(
    imeBottom: Int,
    imeTargetBottom: Int,
    navBottom: Int,
    presentedImeBottom: Int,
): Float {
    val appliedBottom = maxOf(imeBottom, navBottom, presentedImeBottom)
    val targetBottom = maxOf(imeTargetBottom, navBottom)
    return (targetBottom - appliedBottom).coerceAtLeast(0).toFloat()
}

/**
 * Wraps [ComposerSendMotionHost] to also host [ComposerEditMotion] at the same overlay level
 * (above the conversation backdrop blur) without growing `ConversationScreen.kt`.
 */
@Composable
@Suppress("LongParameterList")
internal fun ComposerMotionHost(
    motion: ComposerSendMotion,
    editingMessageId: String?,
    motionEnabled: Boolean = rememberConversationMotionEnabled(),
    settingsMotion: ConversationSettingsMotion? = null,
    chrome: ConversationBarChrome? = null,
    presentedImeBottom: (() -> Int)? = chrome?.presentedImeBottom,
    content: @Composable () -> Unit,
) {
    val editMotion = remember { ComposerEditMotion() }
    val backdrop = LocalFocusedMessageBackdrop.current ?: remember { FocusedMessageBackdrop() }
    editMotion.enabled = motionEnabled
    DisposableEffect(editMotion) { onDispose { editMotion.dispose() } }
    LaunchedEffect(editingMessageId) {
        val activeId = editMotion.flight?.source?.messageIdHex
        if (activeId != null && editingMessageId != activeId) editMotion.clear()
    }
    ComposerSendMotionHost(motion, motionEnabled, settingsMotion) {
        CompositionLocalProvider(
            LocalFocusedMessageBackdrop provides backdrop,
            LocalComposerEditMotion provides editMotion,
        ) {
            content()
            editMotion.DrawFlight(motion, presentedImeBottom)
        }
    }
}

internal fun resolveEditParagraphDirection(layout: TextLayoutResult): ResolvedTextDirection =
    if (layout.lineCount == 0) ResolvedTextDirection.Ltr else layout.getParagraphDirection(0)

/** Smoothly ramps a cold IME target that arrives mid-flight so the landing path never snaps in one frame. */
internal fun blendLateEditImeLiftPx(
    rawLiftPx: Float,
    progress: Float,
    arrivalProgress: Float,
): Float {
    if (rawLiftPx <= 0f) return 0f
    val span = (1f - arrivalProgress).coerceAtLeast(LATE_IME_BLEND_MIN_SPAN)
    val t = ((progress - arrivalProgress) / span).coerceIn(0f, 1f)
    return rawLiftPx * EditFlightEasing.transform(t)
}

private suspend fun runEditFlight(progress: Animatable<Float, AnimationVector1D>) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledMillis = COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale
    if (!scale.isFinite() || scale < 0f || scaledMillis > MAX_SCALED_EDIT_MOTION_MILLIS) return
    // Let frame 0 (handoff overlay + prefilled composer) commit before starting the flight clock.
    withFrameNanos {}
    val deadline = ceil(scaledMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
    withTimeoutOrNull(deadline) {
        progress.animateTo(1f, tween(COMPOSER_EDIT_MOTION_MILLIS, easing = EditFlightEasing))
    }
}

private fun LayoutCoordinates.canvasScreenOrigin(): Offset? =
    takeIf { it.isAttached }?.let { coords ->
        val screen = coords.positionOnScreen()
        if (screen.x.isFinite() && screen.y.isFinite()) screen else coords.boundsInWindow().topLeft
    }

private fun LayoutCoordinates.screenBounds(): Rect? =
    takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 }?.let { coords ->
        val origin = coords.canvasScreenOrigin()
        origin?.let { Rect(it, coords.size.toSize()) }
    }

@Suppress("LongParameterList")
private fun DrawScope.drawEditBorder(
    outline: RoundRect,
    borderPath: Path,
    source: ComposerEditSource,
    sendMotion: ComposerSendMotion,
    progress: Float,
    alpha: Float,
) {
    val strokeWidth = lerpFloat(source.strokeWidthPx, sendMotion.sourceStrokeWidth, progress)
    if (strokeWidth <= 0f) return
    val inset = strokeWidth / 2f

    fun insetCorner(c: CornerRadius) = CornerRadius((c.x - inset).coerceAtLeast(0f), (c.y - inset).coerceAtLeast(0f))

    borderPath.rewind()
    borderPath.addRoundRect(
        RoundRect(
            rect = Rect(outline.left, outline.top, outline.right, outline.bottom).deflate(inset),
            topLeft = insetCorner(outline.topLeftCornerRadius),
            topRight = insetCorner(outline.topRightCornerRadius),
            bottomRight = insetCorner(outline.bottomRightCornerRadius),
            bottomLeft = insetCorner(outline.bottomLeftCornerRadius),
        ),
    )
    drawPath(
        path = borderPath,
        color = lerpColor(source.borderColor, sendMotion.sourceBorder, progress),
        alpha = alpha,
        style = Stroke(strokeWidth),
    )
}

@Suppress("LongParameterList")
private fun DrawScope.drawEditText(
    source: ComposerEditSource,
    destinationLayout: TextLayoutResult?,
    keepSingleLayout: Boolean,
    destEditor: Rect,
    progress: Float,
    fill: Color,
    fallbackDestTextColor: Color,
) {
    val rightAnchored = source.paragraphDirection == ResolvedTextDirection.Rtl
    val anchorX =
        if (rightAnchored) {
            lerpFloat(source.textBoundsOnScreen.right, destEditor.right, progress)
        } else {
            lerpFloat(source.textBoundsOnScreen.left, destEditor.left, progress)
        }
    val textY = lerpFloat(source.textBoundsOnScreen.top, destEditor.top, progress)
    val sourceColor =
        source.layout.layoutInput.style.color
            .takeOrElse { source.contentColor }
    val targetLayout = destinationLayout ?: source.layout
    val targetColor =
        targetLayout.layoutInput.style.color
            .takeOrElse { fallbackDestTextColor }
    val foreground = composerMotionForeground(sourceColor, targetColor, fill)
    val sourceOrigin = Offset(anchorX - if (rightAnchored) source.layout.size.width else 0, textY)
    if (keepSingleLayout) {
        drawText(source.layout, color = foreground, topLeft = sourceOrigin)
        return
    }
    val targetOrigin = Offset(anchorX - if (rightAnchored) targetLayout.size.width else 0, textY)
    val (sourceAlpha, targetAlpha) = editTextCrossfadeAlphas(progress)
    if (sourceAlpha > 0f) drawText(source.layout, color = foreground, topLeft = sourceOrigin, alpha = sourceAlpha)
    if (targetAlpha > 0f) drawText(targetLayout, color = foreground, topLeft = targetOrigin, alpha = targetAlpha)
}

/** Overlapping cross-dissolve prevents a dark brightness flash when bubble and composer wrap differently. */
internal fun editTextCrossfadeAlphas(progress: Float): Pair<Float, Float> {
    val sourceAlpha =
        1f - ((progress - EDIT_SOURCE_TEXT_FADE_START) / EDIT_SOURCE_TEXT_FADE_INTERVAL).coerceIn(0f, 1f)
    val targetAlpha =
        ((progress - EDIT_TARGET_TEXT_FADE_START) / EDIT_TARGET_TEXT_FADE_INTERVAL).coerceIn(0f, 1f)
    return sourceAlpha to targetAlpha
}

internal fun sameLineWrapping(
    source: TextLayoutResult,
    destination: TextLayoutResult?,
): Boolean =
    destination == null ||
        (
            destination.layoutInput.text.text == source.layoutInput.text.text &&
                destination.lineCount == source.lineCount &&
                (0 until source.lineCount).all { line ->
                    destination.getLineStart(line) == source.getLineStart(line) &&
                        destination.getLineEnd(line, visibleEnd = true) == source.getLineEnd(line, visibleEnd = true)
                }
        )
