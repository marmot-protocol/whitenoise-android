@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation

import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageBackdrop
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalFocusedMessageBackdrop
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.util.lerp as lerpFloat

internal const val COMPOSER_EDIT_MOTION_MILLIS = 260
internal const val COMPOSER_EDIT_OVERLAY_TAG = "composer-edit-motion-overlay"
internal const val EDIT_HANDOFF_SCRIM_ALPHA = 0.88f
internal const val EDIT_COMPOSER_REVEAL_START = 0.56f
internal const val EDIT_COMPOSER_REVEAL_SPAN = 0.44f
internal const val EDIT_SHELL_FADE_START = 0.68f
internal const val EDIT_SHELL_FADE_INTERVAL = 0.32f
private const val EDIT_SURFACE_MIN_SCALE = 0.82f
private const val EDIT_SURFACE_MAX_SCALE = 1.18f
private const val EDIT_SOURCE_TEXT_FADE_START = 0.20f
private const val EDIT_SOURCE_TEXT_FADE_INTERVAL = 0.34f
private const val EDIT_TARGET_TEXT_FADE_START = 0.38f
private const val EDIT_TARGET_TEXT_FADE_INTERVAL = 0.34f
internal const val EDIT_MOTION_DEADLINE_BUFFER_MILLIS = 320L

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
    var reactionChrome: EditChromeLayerSnapshot? = null
    var menuChrome: EditChromeLayerSnapshot? = null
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
 * Owns the edit transition from a lifted message bubble into the rising composer pill. Dismisses
 * the popup immediately on tap, starts parting the reaction rail and action menu plus softening the
 * backdrop on frame 0 (no startup freeze), and lands the bubble, text, and composer pill onto the
 * rising keyboard without plunging to the closed bottom or dropping back.
 */
internal class ComposerEditMotion {
    var flight: ComposerEditFlight? by mutableStateOf(null)
        private set

    private var motionEnabled by mutableStateOf(false)
    private var progressState by mutableStateOf<State<Float>?>(null)
    private var chromeProgressState by mutableStateOf<State<Float>?>(null)
    private var activeImeState by mutableStateOf<EditFlightImeState?>(null)
    private var activeSendMotion: ComposerSendMotion? = null
    private var activeMetricsReader: (() -> EditImeMetrics)? = null

    /** Untransformed composer pill anchor captured upstream of the edit-handoff graphics layer. */
    internal var surfaceAnchor: LayoutCoordinates? = null

    /** Host-owned chrome layers so reaction rail and action menu survive immediate popup dismissal. */
    internal var reactionChromeLayer: GraphicsLayer? = null
    internal var menuChromeLayer: GraphicsLayer? = null
    internal var reactionChromeBounds: Rect? = null
    internal var menuChromeBounds: Rect? = null

    /** Pre-scroll visible editor viewport coordinates for clipping long landing drafts cleanly. */
    internal var editorViewport: LayoutCoordinates? = null

    /** Tests without a software IME can disable live soft-keyboard coupling. */
    internal var waitForImeRise: Boolean = true

    /** Optional IME inset provider for deterministic rising-IME unit tests. */
    internal var imeMetricsProvider: (() -> EditImeMetrics)? = null

    var enabled: Boolean
        get() = motionEnabled
        set(eligible) {
            if (motionEnabled && !eligible) clear()
            motionEnabled = eligible
        }

    /** True while the traveling copy owns the message text so the native editor avoids a duplicate layer. */
    val hidesEditorText: Boolean get() = flight != null

    /** Flight 0..1 progress driving bubble morph, text crossfade, remaining backdrop clear, and composer reveal. */
    val handoffProgress: Float
        get() = if (flight == null) 1f else (progressState?.value ?: 0f).coerceIn(0f, 1f)

    /** Immediate frame-0 0..1 progress for parting and fading the handed-off reaction rail and action menu. */
    val chromeDismissProgress: Float
        get() = if (flight == null) 1f else (chromeProgressState?.value ?: 0f).coerceIn(0f, 1f)

    /**
     * Draw-layer alpha for the real composer pill while the message bubble morphs into its bounds,
     * preventing an empty composer rectangle from appearing before the bubble and keyboard align.
     */
    val composerSurfaceAlpha: Float
        get() {
            if (flight == null) return 1f
            val p = progressState?.value ?: 0f
            val imeState = activeImeState
            return imeState?.composerSurfaceAlpha(p)
                ?: ((p - EDIT_COMPOSER_REVEAL_START) / EDIT_COMPOSER_REVEAL_SPAN).coerceIn(0f, 1f)
        }

    /** Computes the live graphics-layer transform keeping composer chrome aligned inside the morphing pill. */
    fun composerSurfaceTransform(): ComposerEditSurfaceTransform {
        val active = flight ?: return ComposerEditSurfaceTransform.Identity
        val p = (progressState?.value ?: 0f).coerceIn(0f, 1f)
        val alpha = composerSurfaceAlpha
        val liveSurface =
            if (alpha > 0f) {
                (surfaceAnchor?.screenBounds() ?: activeSendMotion?.sourceSurface?.screenBounds())
                    ?.takeIf { it.width > 0f && it.height > 0f }
            } else {
                null
            }
        return if (liveSurface == null) {
            ComposerEditSurfaceTransform(alpha, 0f, 0f, 1f, 1f)
        } else {
            val liftPx =
                activeImeState?.let { state ->
                    activeMetricsReader?.invoke()?.let { metrics -> state.effectiveLiftPx(metrics, liveSurface.top) }
                } ?: 0f
            val targetSurface = if (liftPx > 0f) liveSurface.translate(0f, -liftPx) else liveSurface
            val horizontal = editHorizontalProgress(p, chromeDismissProgress)
            val bounds = editFlightBounds(active.source.frameBoundsOnScreen, targetSurface, horizontal, p)
            ComposerEditSurfaceTransform(
                alpha = alpha,
                translationX = bounds.center.x - liveSurface.center.x,
                translationY = bounds.center.y - liveSurface.center.y,
                scaleX = (bounds.width / liveSurface.width).coerceIn(EDIT_SURFACE_MIN_SCALE, EDIT_SURFACE_MAX_SCALE),
                scaleY = (bounds.height / liveSurface.height).coerceIn(EDIT_SURFACE_MIN_SCALE, EDIT_SURFACE_MAX_SCALE),
            )
        }
    }

    var lastRenderedGeometry: ComposerEditFlightGeometry? = null
        private set

    /** Starts a flight for [source], resetting both clocks and the keyboard state; false when motion is off or bounds are empty. */
    fun start(source: ComposerEditSource): Boolean {
        if (!enabled || source.frameBoundsOnScreen.isEmpty || source.textBoundsOnScreen.isEmpty) return false
        lastRenderedGeometry = null
        progressState = null
        chromeProgressState = null
        activeImeState = null
        flight = ComposerEditFlight(source = source)
        return true
    }

    /** Transfers the popup's backdrop scrim and recorded chrome behind the flying bubble. */
    fun attachHandoffScrim(color: Color) {
        val active = flight ?: return
        active.scrimColor = color
        val reactionLayer = reactionChromeLayer
        val reactionBounds = reactionChromeBounds
        if (reactionLayer != null && reactionBounds != null && !reactionLayer.isReleased) {
            active.reactionChrome = EditChromeLayerSnapshot(reactionLayer, reactionBounds)
        }
        val menuLayer = menuChromeLayer
        val menuBounds = menuChromeBounds
        if (menuLayer != null && menuBounds != null && !menuLayer.isReleased) {
            active.menuChrome = EditChromeLayerSnapshot(menuLayer, menuBounds)
        }
    }

    /** Reveals the native editor immediately if the user edits the draft before the flight finishes. */
    fun onUserDraftChanged() {
        if (flight != null) clear()
    }

    /** Ends the flight and drops its clocks, keyboard state and chrome bounds so the native composer shows. */
    fun clear() {
        lastRenderedGeometry = null
        progressState = null
        chromeProgressState = null
        activeImeState = null
        activeSendMotion = null
        activeMetricsReader = null
        reactionChromeBounds = null
        menuChromeBounds = null
        flight = null
    }

    fun dispose() {
        enabled = false
        clear()
    }

    /** Draws the active edit flight overlay: scrim, handed-off chrome, morphing bubble and text. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun DrawFlight(
        sendMotion: ComposerSendMotion,
        presentedImeBottom: (() -> Int)? = null,
    ) {
        val active = flight
        if (active == null || !enabled) return
        val (readMetrics, imeState) = rememberFlightImeState(active, presentedImeBottom)
        val progress = remember(active) { Animatable(0f) }
        val chromeProgress = remember(active) { Animatable(0f) }
        leaseFlightBackdrop(active, progress, chromeProgress, imeState, sendMotion, readMetrics)
        launchFlightAnimation(active, progress, chromeProgress, imeState, readMetrics)
        val fallbackDestTextColor = MaterialTheme.colorScheme.onSurface
        val geometryObserver = LocalComposerEditGeometryObserver.current
        var canvasCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val targetCache = remember(active) { EditDestinationCache() }
        val shielding = rememberEditFlightShielding(active, progress, chromeProgress)
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag(COMPOSER_EDIT_OVERLAY_TAG)
                .editFlightTouchShield(active, shielding)
                .onGloballyPositioned { canvasCoordinates = it },
        ) {
            drawEditFlightFrame(
                active = active,
                surfaceAnchor = surfaceAnchor,
                sendMotion = sendMotion,
                editorViewport = editorViewport,
                canvasCoordinates = canvasCoordinates,
                progress = progress.value.coerceIn(0f, 1f),
                chromeProgress = chromeProgress.value.coerceIn(0f, 1f),
                imeState = imeState,
                metrics = readMetrics(),
                fallbackDestTextColor = fallbackDestTextColor,
                targetCache = targetCache,
                onRendered = { lastRenderedGeometry = it },
                geometryObserver = geometryObserver,
            )
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    /** Remembers the live inset reader and decides once per flight whether it couples to a rising keyboard. */
    private fun rememberFlightImeState(
        active: ComposerEditFlight,
        presentedImeBottom: (() -> Int)?,
    ): Pair<() -> EditImeMetrics, EditFlightImeState> {
        val density = LocalDensity.current
        val configuration = LocalConfiguration.current
        val imeInsets = WindowInsets.ime
        val imeTargetInsets = WindowInsets.imeAnimationTarget
        val navInsets = WindowInsets.navigationBars
        val readMetrics: () -> EditImeMetrics = {
            imeMetricsProvider?.invoke()
                ?: EditImeMetrics(
                    imeBottomPx = imeInsets.getBottom(density),
                    imeTargetBottomPx = imeTargetInsets.getBottom(density),
                    navBottomPx = navInsets.getBottom(density),
                    presentedImeBottomPx = presentedImeBottom?.invoke() ?: 0,
                )
        }
        val hardwareKeyboard = configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        val imeState =
            remember(active) {
                val shouldCouple = waitForImeRise && !hardwareKeyboard && !readMetrics().alreadyOpen
                EditFlightImeState(imeCoupled = shouldCouple)
            }
        return readMetrics to imeState
    }

    /** Runs the flight clocks for [active] and clears the flight when they finish or are cancelled. */
    @Composable
    private fun launchFlightAnimation(
        active: ComposerEditFlight,
        progress: Animatable<Float, AnimationVector1D>,
        chromeProgress: Animatable<Float, AnimationVector1D>,
        imeState: EditFlightImeState,
        readMetrics: () -> EditImeMetrics,
    ) {
        LaunchedEffect(active) {
            try {
                runUnifiedEditFlight(progress, chromeProgress, imeState, readMetrics)
            } finally {
                if (flight === active) clear()
            }
        }
    }

    /** Publishes the flight's clocks and leases the backdrop blur/scrim to the flight for its lifetime. */
    @Composable
    @Suppress("LongParameterList")
    private fun leaseFlightBackdrop(
        active: ComposerEditFlight,
        progress: Animatable<Float, AnimationVector1D>,
        chromeProgress: Animatable<Float, AnimationVector1D>,
        imeState: EditFlightImeState,
        sendMotion: ComposerSendMotion,
        readMetrics: () -> EditImeMetrics,
    ) {
        val backdrop = LocalFocusedMessageBackdrop.current
        val backdropPresence =
            remember(active, progress, chromeProgress) {
                derivedStateOf { editBackdropPresence(progress.value, chromeProgress.value) }
            }
        val hasScrim = active.scrimColor.alpha > 0f
        DisposableEffect(active, progress, chromeProgress, imeState, backdrop, hasScrim, sendMotion) {
            progressState = progress.asState()
            chromeProgressState = chromeProgress.asState()
            activeImeState = imeState
            activeSendMotion = sendMotion
            activeMetricsReader = readMetrics
            if (backdrop != null && hasScrim) backdrop.owner = backdropPresence
            onDispose {
                if (progressState == progress.asState()) progressState = null
                if (chromeProgressState == chromeProgress.asState()) chromeProgressState = null
                if (activeImeState === imeState) activeImeState = null
                if (activeSendMotion === sendMotion) activeSendMotion = null
                if (activeMetricsReader === readMetrics) activeMetricsReader = null
                if (backdrop?.owner === backdropPresence) backdrop.owner = null
            }
        }
    }
}

/** Draws one flight frame; horizontal geometry leads from frame 0, vertical geometry follows the flight. */
@Suppress("LongParameterList")
private fun DrawScope.drawEditFlightFrame(
    active: ComposerEditFlight,
    surfaceAnchor: LayoutCoordinates?,
    sendMotion: ComposerSendMotion,
    editorViewport: LayoutCoordinates?,
    canvasCoordinates: LayoutCoordinates?,
    progress: Float,
    chromeProgress: Float,
    imeState: EditFlightImeState,
    metrics: EditImeMetrics,
    fallbackDestTextColor: Color,
    targetCache: EditDestinationCache,
    onRendered: (ComposerEditFlightGeometry) -> Unit,
    geometryObserver: ((ComposerEditFlightGeometry) -> Unit)?,
) {
    val canvasOrigin = canvasCoordinates?.canvasScreenOrigin() ?: return
    val backdropFactor = editBackdropPresence(progress, chromeProgress)
    val drawnScrimAlpha =
        if (active.scrimColor.alpha > 0f) (backdropFactor * EDIT_HANDOFF_SCRIM_ALPHA).coerceIn(0f, 1f) else 0f
    if (drawnScrimAlpha > 0f) drawRect(active.scrimColor, alpha = drawnScrimAlpha)

    val source = active.source
    val surfaceTransformed = imeState.composerSurfaceAlpha(progress) > 0f
    val resolved = targetCache.resolve(surfaceAnchor, sendMotion, editorViewport, source, surfaceTransformed)
    val liftPx = imeState.effectiveLiftPx(metrics, maxSafeLiftPx = resolved.surface.top)
    val targetSurface = if (liftPx > 0f) resolved.surface.translate(0f, -liftPx) else resolved.surface
    val targetEditor = if (liftPx > 0f) resolved.editor.translate(0f, -liftPx) else resolved.editor
    val targetViewport = if (liftPx > 0f) resolved.viewport.translate(0f, -liftPx) else resolved.viewport
    val horizontal = editHorizontalProgress(progress, chromeProgress)
    val bounds = editFlightBounds(source.frameBoundsOnScreen, targetSurface, horizontal, progress)
    val topRadius = lerpFloat(source.cornerRadiusPx, sendMotion.sourceTopRadius, horizontal)
    val bottomRadius = lerpFloat(source.cornerRadiusPx, sendMotion.sourceBottomRadius, horizontal)
    val fill = lerpColor(source.fill, sendMotion.sourceFill, horizontal)
    val shellAlpha = imeState.shellAlpha(progress)
    val geometry = ComposerEditFlightGeometry(progress, bounds, targetEditor, fill, shellAlpha, drawnScrimAlpha)
    onRendered(geometry)

    val (outline, path) = targetCache.buildShell(bounds, topRadius, bottomRadius)
    val destLayout = sendMotion.sourceLayout?.takeIf { it.layoutInput.text.text == source.text }
    val keepSingleLayout = targetCache.matchesWrapping(source.layout, destLayout)
    val textClip = editFlightBounds(source.frameBoundsOnScreen, targetViewport, horizontal, progress)
    val textColor = fallbackDestTextColor
    translate(-canvasOrigin.x, -canvasOrigin.y) {
        drawEditHandoffChrome(active.reactionChrome, active.menuChrome, chromeProgress, progress)
        if (shellAlpha > 0f) {
            drawPath(path, fill, alpha = shellAlpha)
            drawEditBorder(outline, targetCache.borderPath, source, sendMotion, horizontal, shellAlpha)
        }
        clipPath(path) {
            clipRect(textClip.left, textClip.top, textClip.right, textClip.bottom) {
                val axes = Offset(horizontal, progress)
                drawEditText(source, destLayout, keepSingleLayout, targetEditor, axes, fill, textColor)
            }
        }
        geometryObserver?.invoke(geometry)
    }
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
    val reactionChromeLayer = rememberGraphicsLayer()
    val menuChromeLayer = rememberGraphicsLayer()
    editMotion.reactionChromeLayer = reactionChromeLayer
    editMotion.menuChromeLayer = menuChromeLayer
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

/** Paragraph direction of the first line, defaulting to LTR for empty layouts. */
internal fun resolveEditParagraphDirection(layout: TextLayoutResult): ResolvedTextDirection =
    if (layout.lineCount == 0) ResolvedTextDirection.Ltr else layout.getParagraphDirection(0)

/** Strokes the morphing bubble border, blending width and color toward the composer by [progress]. */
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

/** Draws the edited text, moving its column by [axes] x and its baseline and crossfade by [axes] y. */
@Suppress("LongParameterList")
private fun DrawScope.drawEditText(
    source: ComposerEditSource,
    destinationLayout: TextLayoutResult?,
    keepSingleLayout: Boolean,
    destEditor: Rect,
    axes: Offset,
    fill: Color,
    fallbackDestTextColor: Color,
) {
    val progress = axes.y
    val rightAnchored = source.paragraphDirection == ResolvedTextDirection.Rtl
    val anchorX =
        if (rightAnchored) {
            lerpFloat(source.textBoundsOnScreen.right, destEditor.right, axes.x)
        } else {
            lerpFloat(source.textBoundsOnScreen.left, destEditor.left, axes.x)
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
