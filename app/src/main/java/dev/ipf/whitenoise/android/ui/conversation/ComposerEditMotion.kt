@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation

import android.content.res.Configuration
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.common.withTransitionClock
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationScrim
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageBackdrop
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalFocusedMessageBackdrop
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.util.lerp as lerpFloat

internal const val COMPOSER_EDIT_OVERLAY_TAG = "composer-edit-motion-overlay"
internal const val EDIT_HANDOFF_SCRIM_ALPHA = 0.88f
internal const val EDIT_COMPOSER_REVEAL_START = 0.56f
internal const val EDIT_SHELL_FADE_START = 0.68f

// The pill must cover the timeline before the moving text loses its opaque background.
internal const val EDIT_COMPOSER_REVEAL_SPAN = EDIT_SHELL_FADE_START - EDIT_COMPOSER_REVEAL_START
internal const val EDIT_SHELL_FADE_INTERVAL = 0.32f
private const val EDIT_SURFACE_MIN_SCALE = 0.82f
private const val EDIT_SURFACE_MAX_SCALE = 1.18f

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

    /** Depth of the footer and last line in the measured compact preview, including font scaling. */
    fun lastLineDepth(): Float? {
        val frame = frameBoundsOnScreen
        val text = textBoundsOnScreen
        val layout = textLayout?.takeIf { it.lineCount > 0 }
        if (frame == null || text == null || layout == null) return null
        val top = text.top + layout.getLineTop(layout.lineCount - 1)
        return (frame.bottom - top).takeIf { it > 0f && it <= frame.height }
    }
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
    val preview = BubbleFrameHandoff()
    var reflowStart by mutableStateOf<Float?>(null)
    var fromPopup = false
    var scrimColor by mutableStateOf(initialScrimColor)
}

internal data class ComposerEditFlightGeometry(
    val progress: Float,
    val bounds: Rect,
    val textTarget: Rect,
    val fill: Color,
    val shellAlpha: Float,
    val scrimAlpha: Float = 0f,
    val textClip: Rect,
    val ime: EditImeMetrics,
    val liftPx: Float,
    val textAnchorX: Float,
)

/**
 * Owns the edit transition from a lifted message bubble into the rising composer pill.
 * The popup retains its controls until they finish fading around the replacement picture.
 */
internal class ComposerEditMotion {
    var flight: ComposerEditFlight? by mutableStateOf(null)
        private set

    private var motionEnabled by mutableStateOf(false)
    private var progressState by mutableStateOf<State<Float>?>(null)
    private var activeImeState by mutableStateOf<EditFlightImeState?>(null)
    private var activeSendMotion: ComposerSendMotion? = null
    private var activeMetricsReader: (() -> EditImeMetrics)? = null

    /** Untransformed composer pill anchor captured upstream of the edit-handoff graphics layer. */
    internal var surfaceAnchor: LayoutCoordinates? = null
        set(value) {
            field = value
            val metrics = if (value != null) activeMetricsReader?.invoke() else null
            activeImeState?.updateComposerPlacement(metrics)
        }

    /** Pre-scroll visible editor viewport coordinates for clipping long landing drafts cleanly. */
    internal var editorViewport: LayoutCoordinates? = null

    /** Mounted editor's tap-time prefill and keyboard request, scoped to this conversation. */
    internal var onEditStarted: (() -> Unit)? = null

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
    val hidesEditorText: Boolean get() = handoffProgress < 1f

    /** Flight 0..1 progress driving bubble morph, text reflow, remaining backdrop clear, and composer reveal. */
    val handoffProgress: Float
        get() = if (flight == null) 1f else (progressState?.value ?: 0f).coerceIn(0f, 1f)

    /** Reveal the real pill only after the bubble has traveled far enough to cover it. */
    val composerSurfaceAlpha: Float
        get() = editComposerSurfaceAlpha(activeImeState?.travelProgress(handoffProgress) ?: handoffProgress)

    /** Both windows read this frame's projected edges, even when the popup draws first. */
    fun popupFlightBounds(
        verticalProgress: Float = handoffProgress,
        surface: Rect? = surfaceAnchor?.screenBounds() ?: activeSendMotion?.sourceSurface?.screenBounds(),
    ): Rect? {
        val original = flight?.source
        if (original == null || surface == null) return null
        val live = surface
        val state = activeImeState
        val metrics = activeMetricsReader?.invoke()
        val source = original.frameBoundsOnScreen
        val lift = if (metrics != null && state != null) state.effectiveLiftPx(metrics, live.top) else 0f
        val target = live.translate(0f, -lift)
        val vertical = state?.verticalProgress(source, target, live, verticalProgress, metrics) ?: verticalProgress
        val travel = state?.travelProgress(handoffProgress) ?: handoffProgress
        val height = editHeightProgress(source, target, travel, vertical, flight?.reflowStart)
        return editFlightBounds(source, target, travel, vertical, height)
    }

    /** Computes the live graphics-layer transform keeping composer chrome aligned inside the morphing pill. */
    fun composerSurfaceTransform(action: LayoutCoordinates? = null): ComposerEditSurfaceTransform {
        if (flight == null) return ComposerEditSurfaceTransform.Identity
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
            val bounds = popupFlightBounds(surface = liveSurface) ?: liveSurface
            ComposerEditSurfaceTransform(
                alpha = alpha,
                translationX = bounds.center.x - liveSurface.center.x,
                translationY = bounds.center.y - liveSurface.center.y,
                scaleX = (bounds.width / liveSurface.width).coerceIn(EDIT_SURFACE_MIN_SCALE, EDIT_SURFACE_MAX_SCALE),
                scaleY = (bounds.height / liveSurface.height).coerceIn(EDIT_SURFACE_MIN_SCALE, EDIT_SURFACE_MAX_SCALE),
            ).aroundPill(liveSurface, action?.screenBounds())
        }
    }

    var lastRenderedGeometry: ComposerEditFlightGeometry? by mutableStateOf(null)
        private set

    /** Starts a flight for [source] with fresh progress and keyboard state if motion and bounds permit. */
    fun start(source: ComposerEditSource): Boolean {
        if (!enabled || source.frameBoundsOnScreen.isEmpty || source.textBoundsOnScreen.isEmpty) return false
        lastRenderedGeometry = null
        progressState = null
        activeImeState = null
        flight?.preview?.release()
        flight = ComposerEditFlight(source = source)
        return true
    }

    /** Keep the menu backdrop color during the edit flight. */
    fun attachHandoffScrim(color: Color) {
        val active = flight ?: return
        active.scrimColor = color
    }

    /** Reveals the native editor immediately if the user edits the draft before the flight finishes. */
    fun onUserDraftChanged() {
        if (flight != null) clear()
    }

    /** Ends the flight and drops its progress and keyboard state so the native composer shows. */
    fun clear() {
        lastRenderedGeometry = null
        progressState = null
        activeImeState = null
        activeSendMotion = null
        activeMetricsReader = null
        flight?.preview?.release()
        flight = null
    }

    fun dispose() {
        enabled = false
        clear()
    }

    /** Draws the active edit flight overlay: morphing bubble and text. */
    @Composable
    fun DrawFlight(
        sendMotion: ComposerSendMotion,
        presentedImeBottom: (() -> Int)? = null,
    ) {
        val active = flight
        if (active == null || !enabled) return
        val (readMetrics, imeState) = rememberFlightImeState(active, presentedImeBottom)
        val progress = remember(active) { AnimationState(0f) }
        leaseFlightBackdrop(active, progress, imeState, sendMotion, readMetrics)
        launchFlightAnimation(active, progress, imeState, readMetrics)
        val view = LocalView.current
        val fallbackColor = MaterialTheme.colorScheme.onSurface
        val geometryObserver = LocalComposerEditGeometryObserver.current
        val targetCache = remember(active) { EditDestinationCache() }
        val shielding = rememberEditFlightShielding(active, progress)
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag(COMPOSER_EDIT_OVERLAY_TAG)
                .editFlightTouchShield(active, shielding)
                .onGloballyPositioned {
                    imeState.canvasCoordinates = it
                    if (active.fromPopup) active.preview.beforeDraw(view)
                },
        ) {
            drawEditFlightFrame(
                active = active,
                surfaceAnchor = surfaceAnchor,
                sendMotion = sendMotion,
                editorViewport = editorViewport,
                handoff = progress.value.coerceIn(0f, 1f),
                imeState = imeState,
                metrics = readMetrics(),
                fallbackColor = fallbackColor,
                targetCache = targetCache,
                onRendered = {
                    lastRenderedGeometry = it
                    active.preview.drawn(view)
                },
                geometryObserver = geometryObserver,
            )
        }
    }

    @Composable
    /** Remembers the live inset reader and decides once per flight whether it couples to a rising keyboard. */
    private fun rememberFlightImeState(
        active: ComposerEditFlight,
        presentedImeBottom: (() -> Int)?,
    ): Pair<() -> EditImeMetrics, EditFlightImeState> {
        val readMetrics = rememberEditImeMetrics(presentedImeBottom) { imeMetricsProvider?.invoke() }
        val hardwareKeyboard = LocalConfiguration.current.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        val imeState =
            remember(active) {
                val metrics = readMetrics()
                val floatingKeyboard = metrics.imeVisible && !metrics.expectsDockedIme && !metrics.imeStartedRising
                val shouldCouple = waitForImeRise && !hardwareKeyboard && !floatingKeyboard && !metrics.alreadyDocked
                EditFlightImeState(imeCoupled = shouldCouple)
            }
        return readMetrics to imeState
    }

    /** Runs the shared transition and clears it on completion or cancellation. */
    @Composable
    private fun launchFlightAnimation(
        active: ComposerEditFlight,
        progress: AnimationState<Float, AnimationVector1D>,
        imeState: EditFlightImeState,
        readMetrics: () -> EditImeMetrics,
    ) {
        LaunchedEffect(active) {
            try {
                withTransitionClock {
                    if (active.fromPopup) active.preview.awaitEditStart(imeState, progress, readMetrics)
                    if (flight !== active || (active.fromPopup && !active.preview.isReleased)) {
                        return@withTransitionClock
                    }
                    if (runUnifiedEditFlight(progress, imeState, readMetrics)) {
                        awaitEditLandingDraw(readMetrics) { lastRenderedGeometry }
                    }
                }
            } finally {
                if (flight === active) clear()
            }
        }
    }

    /** Publishes the flight's progress and leases the backdrop blur/scrim to the flight for its lifetime. */
    @Composable
    @Suppress("LongParameterList")
    private fun leaseFlightBackdrop(
        active: ComposerEditFlight,
        progress: AnimationState<Float, AnimationVector1D>,
        imeState: EditFlightImeState,
        sendMotion: ComposerSendMotion,
        readMetrics: () -> EditImeMetrics,
    ) {
        val backdrop = LocalFocusedMessageBackdrop.current
        val backdropPresence =
            remember(active, progress) {
                derivedStateOf { editBackdropPresence(progress.value) }
            }
        val hasScrim = active.scrimColor.alpha > 0f
        DisposableEffect(active, progress, imeState, backdrop, hasScrim, sendMotion) {
            progressState = progress
            activeImeState = imeState
            activeSendMotion = sendMotion
            activeMetricsReader = readMetrics
            if (surfaceAnchor?.isAttached == true) imeState.updateComposerPlacement(readMetrics())
            if (backdrop != null && hasScrim) backdrop.owner = backdropPresence
            onDispose {
                if (progressState == progress) progressState = null
                if (activeImeState === imeState) activeImeState = null
                if (activeSendMotion === sendMotion) activeSendMotion = null
                if (activeMetricsReader === readMetrics) activeMetricsReader = null
                if (backdrop?.owner === backdropPresence) backdrop.owner = null
            }
        }
    }
}

/** Clear the backdrop before the real editor, which is inside the blurred layer, becomes visible. */
internal fun editBackdropPresence(p: Float): Float = (1f - p / EDIT_COMPOSER_REVEAL_START).coerceIn(0f, 1f)

private fun ComposerEditFlight.scrimAlpha(progress: Float): Float =
    if (scrimColor.alpha > 0f) (editBackdropPresence(progress) * EDIT_HANDOFF_SCRIM_ALPHA).coerceIn(0f, 1f) else 0f

/** Draws both axes of the flight together, keeping the bubble clear of the live keyboard. */
@Suppress("LongParameterList")
private fun DrawScope.drawEditFlightFrame(
    active: ComposerEditFlight,
    surfaceAnchor: LayoutCoordinates?,
    sendMotion: ComposerSendMotion,
    editorViewport: LayoutCoordinates?,
    handoff: Float,
    imeState: EditFlightImeState,
    metrics: EditImeMetrics,
    fallbackColor: Color,
    targetCache: EditDestinationCache,
    onRendered: (ComposerEditFlightGeometry) -> Unit,
    geometryObserver: ((ComposerEditFlightGeometry) -> Unit)?,
) {
    val canvasOrigin = imeState.canvasCoordinates?.canvasScreenOrigin() ?: return
    val source = active.source
    val resolved = targetCache.resolve(surfaceAnchor, sendMotion, editorViewport, source)
    val liftPx = imeState.effectiveLiftPx(metrics, resolved.surface.top, recordDraw = true)
    val targetSurface = if (liftPx != 0f) resolved.surface.translate(0f, -liftPx) else resolved.surface
    val targetEditor = if (liftPx != 0f) resolved.editor.translate(0f, -liftPx) else resolved.editor
    val targetViewport = if (liftPx != 0f) resolved.viewport.translate(0f, -liftPx) else resolved.viewport
    val origin = source.frameBoundsOnScreen
    val progress = imeState.travelProgress(handoff)
    val vertical = imeState.verticalProgress(origin, targetSurface, resolved.surface, handoff, metrics)
    val destLayout = sendMotion.sourceLayout?.takeIf { it.layoutInput.text.text == source.text }
    val shrinking = targetSurface.height < origin.height
    val reflow = targetCache.reflowStart(source, destLayout, targetEditor, targetViewport, shrinking)
    active.reflowStart = reflow
    val height = editHeightProgress(origin, targetSurface, progress, vertical, reflow)
    val bounds = editFlightBounds(origin, targetSurface, progress, vertical, height)
    val topRadius = lerpFloat(source.cornerRadiusPx, sendMotion.sourceTopRadius, progress)
    val bottomRadius = lerpFloat(source.cornerRadiusPx, sendMotion.sourceBottomRadius, progress)
    // Keep the original fill and border until the bubble moves, then match the editor before reveal.
    val tone = 1f - editBackdropPresence(progress)
    val fill = lerpColor(source.fill, sendMotion.sourceFill, tone)
    val shellAlpha = editShellAlpha(progress)
    val (outline, path) = targetCache.buildShell(bounds, topRadius, bottomRadius)
    val textClip = editTextViewport(bounds, targetSurface, targetViewport, progress, reflow == null, reflow ?: 1f)
    val rewrapped = useEditorWrapping(reflow == null, progress, reflow ?: 1f)
    val sameWrapEditor = destLayout.takeIf { reflow == null }
    val textOrigin = source.editTextOrigin(targetSurface, targetEditor, bounds, progress, height, sameWrapEditor)
    val geometry =
        ComposerEditFlightGeometry(
            progress,
            bounds,
            targetEditor,
            fill,
            shellAlpha,
            active.scrimAlpha(handoff),
            textClip,
            metrics,
            liftPx,
            textOrigin.x,
        )
    translate(-canvasOrigin.x, -canvasOrigin.y) {
        if (shellAlpha > 0f) {
            drawPath(path, fill, alpha = shellAlpha)
            drawEditBorder(outline, targetCache.borderPath, source, sendMotion, tone, shellAlpha)
        }
        // The native editor and its caret own the first landed frame, even when the IME is late.
        if (progress < 1f) {
            clipPath(path) {
                clipRect(textClip.left, textClip.top, textClip.right, textClip.bottom) {
                    drawEditText(source, destLayout, rewrapped, textOrigin, fill, fallbackColor, textClip, targetCache)
                }
            }
        }
        onRendered(geometry)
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
            ConversationScrim(backdrop, editMotion)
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

/** Fit the visible layout uniformly about its leading edge until it has room at full size. */
internal fun editLineScale(
    space: Float,
    extent: Float,
): Float = if (extent > 0f) (space / extent).coerceIn(0f, 1f) else 1f

/** Draw one readable layout per frame, even when the editor wraps the draft at different words. */
@Suppress("LongParameterList")
private fun DrawScope.drawEditText(
    source: ComposerEditSource,
    destinationLayout: TextLayoutResult?,
    rewrapped: Boolean,
    textOrigin: Offset,
    fill: Color,
    fallbackColor: Color,
    clip: Rect,
    cache: EditDestinationCache,
) {
    val rightAnchored = source.paragraphDirection == ResolvedTextDirection.Rtl
    val sourceColor =
        source.layout.layoutInput.style.color
            .takeOrElse { source.contentColor }
    val targetLayout = destinationLayout ?: source.layout
    val targetColor =
        destinationLayout
            ?.layoutInput
            ?.style
            ?.color
            ?.takeOrElse { fallbackColor } ?: fallbackColor
    val foreground = composerMotionForeground(sourceColor, targetColor, fill)
    val layout = if (rewrapped) targetLayout else source.layout
    val left = textOrigin.x - if (rightAnchored) layout.size.width else 0
    val topLeft = Offset(left, textOrigin.y)
    val fit = cache.lineScale(layout, clip, textOrigin.x, rightAnchored)
    if (fit < 1f) {
        scale(fit, pivot = textOrigin) { drawText(layout, color = foreground, topLeft = topLeft) }
    } else {
        drawText(layout, color = foreground, topLeft = topLeft)
    }
}

/** Read the edit id here so switching drafts does not rebuild the whole conversation. */
@Composable
@Suppress("LongParameterList")
internal fun ConversationMotionHost(
    motion: ComposerSendMotion,
    controller: ConversationController,
    motionEnabled: Boolean,
    settingsMotion: ConversationSettingsMotion,
    chrome: ConversationBarChrome,
    content: @Composable () -> Unit,
) {
    ComposerMotionHost(motion, controller.editingMessageId, motionEnabled, settingsMotion, chrome, content = content)
}
