package dev.ipf.whitenoise.android.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.ceil
import kotlin.math.floor
import androidx.compose.ui.graphics.lerp as lerpColor

/**
 * Geometry only: no text, bitmap, input, focus or route state enters a handoff. Live registrations
 * admit each endpoint. The source is captured before the same composition replaces its child.
 */
internal class MeasuredControlHandoff(
    initialDestination: Any?,
    val morphSurface: Boolean = false,
    // Composer insets can move during entry; other controls retain the existing settle-on-movement policy.
    private val followMovingTarget: Boolean = false,
    private val closeDestination: Any? = null,
    private val separateContentFade: Boolean = false,
) {
    private val live = mutableStateMapOf<Any, Pair<Any, Rect>>()
    private var previous = initialDestination
    private var start: Rect? by mutableStateOf(null)
    private var end: Rect? by mutableStateOf(null)
    private val progress = Animatable(1f)
    private val surfaces = mutableStateMapOf<Any, ControlMorphSurface>()
    private var originSurface: ControlMorphSurface? = null
    private var originRadius = 0f
    private var originDecorationAlpha = 0f
    private var originContentAlpha = 1f
    private var boundsStartFraction by mutableStateOf(0f)
    private var request: Any? = null
    private var prepared = false
    private var enteringFromLauncher = false
    private var enabled by mutableStateOf(true)
    private var awaitingFrame by mutableStateOf(false)
    private var retirement: ControlMorphRetirement? by mutableStateOf(null)
    private var hiddenPressUptime = Long.MIN_VALUE
    private val fraction: Float get() = if (awaitingFrame) 0f else progress.value

    // Material chrome is selected in composition. Keep its final replacement until that
    // composition commits, including a finish triggered after composition by the frame clock.
    val retirementToken: Any? get() = retirement?.token
    private val retiring: Boolean
        get() =
            retirement != null &&
                retirement?.destination == previous &&
                enabled &&
                targetBounds != null &&
                surfaces[previous] != null
    val presentationActive: Boolean get() = active || retiring
    val presentationBounds: Rect? get() = renderedBounds ?: targetBounds.takeIf { retiring }
    val presentationSurface: ControlMorphSurface?
        get() = if (active) renderedSurface else surfaces[previous].takeIf { retiring }
    val presentationRadius: Float get() = if (active) renderedRadius else presentationSurface?.radius ?: 0f
    val presentationDecorationAlpha: Float
        get() = if (active) renderedDecorationAlpha else presentationSurface?.decorationAlpha ?: 0f

    /** Only the exact settled composition may retire its replacement artwork. */
    fun acknowledgeRetirement(
        token: Any?,
        destination: Any?,
    ) {
        val pending = retirement ?: return
        if (!active && destination == previous && pending.token === token) retirement = null
    }

    /** Live endpoint content uses the existing clock, read only during drawing/layer placement. */
    val renderedContentAlpha: Float
        get() {
            if (!active) return 1f
            val targetDecoration = surfaces[previous]?.decorationAlpha ?: originDecorationAlpha
            val phased = separateContentFade && (originDecorationAlpha > 0f || targetDecoration > 0f)
            return morphContentAlpha(originContentAlpha, 1f - targetDecoration, fraction, phased)
        }

    val destination: Any? get() = previous
    val targetBounds: Rect? get() = previous?.let { live[it]?.second }
    val active: Boolean get() = morphSurface && enabled && start != null
    val entranceActive: Boolean get() = active && enteringFromLauncher
    val renderedSurface: ControlMorphSurface?
        get() =
            interpolateControlMorphSurface(
                from = originSurface,
                to = surfaces[previous],
                fraction = fraction,
                radius = renderedRadius,
                decorationAlpha = renderedDecorationAlpha,
            )
    val renderedRadius: Float
        get() {
            val from = originRadius
            val to = surfaces[previous]?.radius ?: from
            return from + (to - from) * fraction
        }

    /** Optional bridge artwork follows the same clock and captures its opacity when reversing. */
    val renderedDecorationAlpha: Float
        get() {
            val to = surfaces[previous]?.decorationAlpha ?: originDecorationAlpha
            return morphDecorationAlpha(originDecorationAlpha, to, fraction, separateContentFade)
        }

    /** Retains geometry/artwork only, never an editor, draft or recording session. */
    fun reportSurface(
        key: Any,
        surface: ControlMorphSurface,
    ) {
        surfaces[key] = surface
    }

    /** An input gesture immediately exposes the settled, authoritative endpoint. */
    fun finish() {
        if (active) {
            val bounds = targetBounds
            val surface = surfaces[previous]
            retirement =
                if (bounds != null && surface != null) ControlMorphRetirement(Any(), previous) else null
        }
        request = null
        start = null
        end = null
    }

    /**
     * Settles the morph for the press at [uptimeMillis] and reports whether its content was still invisible.
     * Every handler of the same press gets the same answer, even after an outer handler already settled it.
     */
    fun settlePress(uptimeMillis: Long): Boolean {
        if (active && renderedContentAlpha <= 0f) hiddenPressUptime = uptimeMillis
        finish()
        return hiddenPressUptime == uptimeMillis
    }

    /**
     * Called before the new endpoint draws. An optional same-owner continuation captures only an
     * already-active motion; a settled owner never starts an animation merely because its route changes.
     */
    fun prepare(
        destination: Any?,
        allowed: Boolean,
        continueActiveMotion: Boolean = false,
        entranceOrigin: Rect? = null,
    ): Any {
        val continuesSameOwner = continueActiveMotion && active && previous == destination
        val token = Any()
        val continuingEntrance = continuesSameOwner && enteringFromLauncher
        val measuredOrigin = captureOrigin()
        val launcher = initialLauncherOrigin(entranceOrigin, measuredOrigin, prepared)
        prepared = true
        enteringFromLauncher = launcher != null || continuingEntrance
        val from = measuredOrigin ?: launcher
        val source = previous
        val canMove = canPrepareMovement(previous, destination, allowed, from, continuesSameOwner, launcher != null)
        if (active) {
            originSurface = renderedSurface
            originRadius = renderedRadius
            // Read the outgoing content phase before replacing the pen opacity that selects it.
            originContentAlpha = if (reopensFromClose(source, destination)) 0f else renderedContentAlpha
            originDecorationAlpha = renderedDecorationAlpha
        } else {
            val settled = surfaces[source]
            val sourceDecoration = settled?.decorationAlpha ?: 0f
            originSurface = settled
            originRadius = settled?.radius ?: launcher?.let { minOf(it.width, it.height) / 2f } ?: 0f
            originDecorationAlpha = sourceDecoration
            originContentAlpha = 1f - sourceDecoration
        }
        retirement = null
        boundsStartFraction = 0f
        previous = destination
        enabled = allowed
        request = token
        awaitingFrame = true
        if (!canMove) {
            start = null
            end = null
        } else {
            start = from
            end = from
        }
        return token
    }

    /** Leaving the chat already removed the closing editor, so a reopen reveals the remounted content from zero. */
    private fun reopensFromClose(
        source: Any?,
        destination: Any?,
    ): Boolean = separateContentFade && closeDestination != null && source == closeDestination && destination != source

    private val motionDirection: SurfaceMotion
        get() = if (previous != null && previous == closeDestination) SurfaceMotion.Close else SurfaceMotion.Open

    /** New placement supplies the destination; a missing endpoint never waits or revives later. */
    suspend fun animatePrepared(token: Any) {
        if (request !== token || start == null) return
        withFrameNanos { }
        val target = targetBounds.takeIf { request === token }
        if (target == null) {
            if (request === token) finish()
            return
        }
        end = target
        progress.snapTo(0f)
        awaitingFrame = false
        progress.animateTo(1f, motionDirection.spec())
        if (request === token) finish()
    }

    /** Current draw geometry is the reversal origin, never a fresh copy of the old endpoint. */
    val renderedBounds: Rect?
        get() =
            start?.let { from ->
                (if (morphSurface) targetBounds ?: end else end)?.let { to ->
                    val remaining = 1f - boundsStartFraction
                    val boundsFraction =
                        if (remaining > 0f) ((fraction - boundsStartFraction) / remaining).coerceIn(0f, 1f) else 1f
                    lerp(from, to, if (morphSurface) boundsFraction else progress.value)
                }
            }

    /** Captures only the currently mounted source or an active interruption, never stale history. */
    fun captureOrigin(): Rect? = renderedBounds ?: live[previous]?.second

    /** A subtle outline leaves the authoritative live control readable and immediately usable. */
    val opacity: Float get() = (1f - progress.value) * 0.55f

    /** Reports measured window bounds; zero-sized or clipped endpoints cannot admit a handoff. */
    fun report(
        key: Any,
        token: Any,
        bounds: Rect,
    ) {
        val positiveSize = bounds.width > 0f && bounds.height > 0f
        val finiteOrigin = bounds.left.isFinite() && bounds.top.isFinite()
        if (positiveSize && finiteOrigin) {
            val movingTarget = active && !awaitingFrame && key == previous
            val moved = live[key]?.second?.let { it != bounds } == true
            if (movingTarget && moved) {
                if (followMovingTarget && fraction < 1f) {
                    // Follow composer insets without restarting the clock or jumping to its new placement.
                    start = renderedBounds
                    boundsStartFraction = fraction
                } else {
                    finish()
                }
            }
            live[key] = token to bounds
        } else {
            remove(key, token)
        }
    }

    /** An outgoing instance cannot remove a replacement with the same endpoint key. */
    fun remove(
        key: Any,
        token: Any,
    ) {
        if (live[key]?.first === token) {
            if (key == previous) retirement = null
            live.remove(key)
            surfaces.remove(key)
            if (active && key == previous) finish()
        }
    }

    /**
     * One committed layout frame supplies the new endpoint. Absent endpoints use direct
     * presentation; late unrelated mounts do not revive an old navigation animation.
     */
    suspend fun moveTo(
        destination: Any?,
        enabled: Boolean,
        origin: Rect?,
    ) {
        val source = previous
        previous = destination
        val hasEndpoints = source != null && destination != null
        if (!enabled || !hasEndpoints || source == destination) {
            start = null
            end = null
            progress.snapTo(1f)
            return
        }
        withFrameNanos { }
        val target = live[destination]?.second
        if (origin == null || target == null) {
            start = null
            end = null
            return
        }
        start = origin
        end = target
        progress.snapTo(0f)
        progress.animateTo(1f, motionDirection.spec())
        start = null
        end = null
    }
}

/** Clears all retained geometry when the caller's account/runtime owner changes. */
@Composable
internal fun rememberMeasuredControlHandoff(
    owner: Any?,
    destination: Any?,
    morphSurface: Boolean = false,
    followMovingTarget: Boolean = false,
    closeDestination: Any? = null,
    separateContentFade: Boolean = false,
): MeasuredControlHandoff =
    remember(owner, morphSurface, followMovingTarget, closeDestination, separateContentFade) {
        MeasuredControlHandoff(destination, morphSurface, followMovingTarget, closeDestination, separateContentFade)
    }

/** Measures the actual endpoint without changing its size, focus, hit target or semantics. */
@Composable
internal fun Modifier.controlHandoffEndpoint(
    state: MeasuredControlHandoff?,
    key: Any,
): Modifier {
    val token = remember(state, key) { Any() }
    DisposableEffect(state, key, token) { onDispose { state?.remove(key, token) } }
    return onPlaced {
        val raw = Rect(it.positionInWindow(), it.size.toSize())
        val visible = it.boundsInWindow()
        val unclippedStart =
            kotlin.math.abs(raw.left - visible.left) < 0.5f &&
                kotlin.math.abs(raw.top - visible.top) < 0.5f
        val unclippedEnd =
            kotlin.math.abs(raw.right - visible.right) < 0.5f &&
                kotlin.math.abs(raw.bottom - visible.bottom) < 0.5f
        val whole = unclippedStart && unclippedEnd
        state?.report(key, token, if (whole) raw else Rect.Zero)
    }
}

/** Draws only an empty measured outline above live content; it adds no interactive child. */
@Composable
internal fun MeasuredControlHandoffHost(
    state: MeasuredControlHandoff,
    destination: Any?,
    modifier: Modifier = Modifier,
    allowed: Boolean = true,
    outlineVisible: () -> Boolean = { true },
    content: @Composable () -> Unit,
) {
    val enabled = rememberSystemAnimationsEnabled() && allowed
    val color = MaterialTheme.colorScheme.outline
    var origin by remember(state) { mutableStateOf(Offset.Zero) }
    val transitionOrigin = remember(state, destination, enabled) { state.captureOrigin() }
    val prepared =
        remember(state, destination, enabled) {
            if (state.morphSurface) state.prepare(destination, enabled) else null
        }
    LaunchedEffect(state, destination, enabled) {
        if (prepared != null) state.animatePrepared(prepared) else state.moveTo(destination, enabled, transitionOrigin)
    }
    Box(
        modifier
            .onPlaced { origin = it.positionInWindow() }
            .drawWithContent {
                drawContent()
                if (enabled && state.presentationActive) {
                    drawMorphBridge(state, origin)
                } else if (enabled && !state.morphSurface && outlineVisible()) {
                    state.renderedBounds?.let { windowBounds ->
                        val bounds = windowBounds.translate(-origin)
                        drawRoundRect(
                            color = color.copy(alpha = state.opacity),
                            topLeft = bounds.topLeft,
                            size = bounds.size,
                            cornerRadius = CornerRadius(minOf(bounds.height / 2f, 24.dp.toPx())),
                            style = Stroke(1.dp.toPx()),
                        )
                    }
                }
            },
    ) { content() }
}

/** Stable artwork shared by two container shapes; it contains no content or behavior. */
internal data class ControlMorphSurface(
    val fill: Color,
    val border: Color?,
    val radius: Float,
    val stroke: Float,
    val decorationAlpha: Float = 0f,
)

/** Target-only artwork: no input, route content or second animation clock is retained. */
private data class ControlMorphRetirement(
    val token: Any,
    val destination: Any?,
)

/** Paints one real endpoint's container; content remains unscaled and keeps its existing input owner. */
@Composable
internal fun Modifier.controlMorphSurface(
    state: MeasuredControlHandoff?,
    key: Any,
    artwork: ControlMorphSurface,
    nativeChromeSettled: Boolean,
): Modifier {
    val fill = artwork.fill
    val retirementToken = state?.retirementToken
    // This flag is the very value used to select Material chrome, including FAB
    // subcomposition. The outer host cannot acknowledge that child's application.
    SideEffect {
        if (nativeChromeSettled) state?.acknowledgeRetirement(retirementToken, key)
    }
    var origin by remember(state, key) { mutableStateOf(Offset.Zero) }
    return controlHandoffEndpoint(state, key)
        .onPlaced {
            origin = it.positionInWindow()
            state?.reportSurface(key, artwork)
        }.onPreviewKeyEvent {
            state?.finish()
            false
        }.pointerInput(state, key) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.firstOrNull { it.pressed }?.let { state?.settlePress(it.uptimeMillis) }
                }
            }
        }.drawWithContent {
            if (state?.presentationActive != true) {
                // Original Material chrome owns every settled pixel, including its inset border.
                drawContent()
                return@drawWithContent
            }
            // Source content is never photographed or carried into another route.
            if (state.destination != key) return@drawWithContent
            val shape = state.presentationBounds?.translate(-origin) ?: Rect(Offset.Zero, size)
            val corner = state.presentationRadius
            val path = Path().apply { addRoundRect(RoundRect(shape, CornerRadius(corner))) }
            clipPath(path) {
                drawRoundRect(
                    state.presentationSurface?.fill ?: fill,
                    shape.topLeft,
                    shape.size,
                    CornerRadius(corner),
                )
                this@drawWithContent.drawContent()
            }
        }
}

/** Outgoing route pixels have no live controls or editor semantics. A static local would recompose all of them. */
internal val LocalControlHandoffEndpointCurrent = compositionLocalOf { true }

/** User input settles decoration without delaying the underlying command. */
internal val LocalFinishControlMorph = staticCompositionLocalOf<() -> Unit> { {} }

/** Paints the container bridge above route pixels; the shell places dictation controls afterward. */
private fun DrawScope.drawMorphBridge(
    state: MeasuredControlHandoff,
    origin: Offset,
) {
    val windowBounds = state.presentationBounds
    val surface = state.presentationSurface
    if (windowBounds == null || surface == null) return
    val bounds = windowBounds.translate(-origin)
    // The live destination paints inside its own bounds; only the bridge paints outside it.
    val cutout = state.targetBounds?.translate(-origin)?.let(::wholePixelCutout)
    val corner = CornerRadius(state.presentationRadius)
    if (cutout != null) {
        clipRect(
            cutout.left,
            cutout.top,
            cutout.right,
            cutout.bottom,
            clipOp = androidx.compose.ui.graphics.ClipOp.Difference,
        ) {
            drawRoundRect(surface.fill, bounds.topLeft, bounds.size, corner)
        }
    } else {
        drawRoundRect(surface.fill, bounds.topLeft, bounds.size, corner)
    }
    val border = surface.border
    if (border != null) {
        drawControlMorphOutline(bounds, state.presentationRadius, border, surface.stroke)
    }
}

/** A first appearance accepts only a finite current launcher, never a late registration. */
private fun initialLauncherOrigin(
    origin: Rect?,
    measuredOrigin: Rect?,
    prepared: Boolean,
): Rect? =
    origin?.takeIf {
        !prepared &&
            measuredOrigin == null &&
            it.width > 0f &&
            it.height > 0f &&
            it.left.isFinite() &&
            it.top.isFinite() &&
            it.right.isFinite() &&
            it.bottom.isFinite()
    }

/** Reads the old endpoint before prepare replaces it; exclusions retain direct presentation. */
private fun canPrepareMovement(
    previous: Any?,
    destination: Any?,
    allowed: Boolean,
    from: Rect?,
    continuesSameOwner: Boolean,
    hasLauncher: Boolean,
): Boolean =
    destination != null &&
        (previous != null || hasLauncher) &&
        allowed &&
        (previous != destination || continuesSameOwner || hasLauncher) &&
        from != null

internal fun wholePixelCutout(rect: Rect): Rect? {
    val cutLeft = ceil(rect.left)
    val cutTop = ceil(rect.top)
    val cutRight = floor(rect.right)
    val cutBottom = floor(rect.bottom)
    return if (cutLeft < cutRight && cutTop < cutBottom) Rect(cutLeft, cutTop, cutRight, cutBottom) else null
}

private fun interpolateControlMorphSurface(
    from: ControlMorphSurface?,
    to: ControlMorphSurface?,
    fraction: Float,
    radius: Float,
    decorationAlpha: Float,
): ControlMorphSurface? =
    when {
        from == null -> to
        to == null -> from
        else -> {
            val t = fraction.coerceIn(0f, 1f)
            val fromBorder = from.border
            val toBorder = to.border
            val border =
                when {
                    fromBorder == null && toBorder == null -> null
                    fromBorder == null -> toBorder?.copy(alpha = toBorder.alpha * t)
                    toBorder == null -> fromBorder.copy(alpha = fromBorder.alpha * (1f - t))
                    else -> lerpColor(fromBorder, toBorder, t)
                }
            ControlMorphSurface(
                fill = lerpColor(from.fill, to.fill, t),
                border = border,
                radius = radius,
                stroke = from.stroke + (to.stroke - from.stroke) * t,
                decorationAlpha = decorationAlpha,
            )
        }
    }

/** Pointer, keyboard and accessibility activation all finish the same decorative transition first. */
@Composable
internal fun settleControlMorph(action: () -> Unit): () -> Unit {
    val finish = LocalFinishControlMorph.current
    return {
        finish()
        action()
    }
}
