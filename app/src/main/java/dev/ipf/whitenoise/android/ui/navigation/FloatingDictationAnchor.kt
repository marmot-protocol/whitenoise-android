@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.AccountActionColors
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoff
import kotlin.math.roundToInt

/** Visible layout obstacles owned by the current route or persistent shell chrome. */
internal class FloatingDictationAnchor {
    private val bounds = mutableStateMapOf<Any, Rect>()
    private val composerFabObstacles = mutableStateMapOf<Any, Boolean>()
    private val composerControls = mutableStateMapOf<Any, Rect>()

    var composerControlColors: AccountActionColors? by mutableStateOf(null)
        private set
    val composerControlBounds: Rect? get() = composerControls.values.lastOrNull()

    /** Reports inline slot styling and removes a token whose measured slot has no area. */
    fun reportComposerControls(
        token: Any,
        rect: Rect,
        colors: AccountActionColors? = null,
    ) {
        composerControlColors = colors
        if (rect.width > 0f && rect.height > 0f) composerControls[token] = rect else composerControls.remove(token)
    }

    /** Releases one inline slot and clears its colors only after the final composer slot leaves. */
    fun removeComposerControls(token: Any) {
        composerControls.remove(token)
        if (composerControls.isEmpty()) composerControlColors = null
    }

    private val footerViewports = mutableStateMapOf<Any, Rect>()
    private val capsuleSlots = mutableStateMapOf<Any, Rect>()
    private val footerScrolls = mutableMapOf<Any, ScrollState>()

    /** A short footer scrolls one reserved slot with its actions; the shell still owns the capsule. */
    val scrollingCapsule: Pair<Rect, Rect>?
        get() =
            selectedFooter()?.let { (token, viewport) ->
                capsuleSlots[token]?.let { slot -> slot to viewport }
            }

    /** Publishes a measured clipping viewport separately from the un-clipped scrolling slot. */
    fun reportFooter(
        token: Any,
        viewport: Rect? = null,
        slot: Rect? = null,
        scroll: ScrollState? = null,
    ) {
        if (viewport != null) {
            if (viewport.width <= 0f || viewport.height <= 0f) {
                remove(token)
                return
            }
            footerViewports[token] = viewport
        }
        if (slot != null) capsuleSlots[token] = slot
        if (scroll != null) footerScrolls[token] = scroll
    }

    /** Both hit regions use the same scroll mutex, so a new drag cancels the other region's fling. */
    val scrollingState: ScrollState?
        get() = selectedFooter()?.key?.let(footerScrolls::get)

    /** Incomplete or offscreen outgoing registrations cannot hide the current control. */
    private fun selectedFooter(): Map.Entry<Any, Rect>? =
        footerViewports.entries
            .filter { (token, viewport) ->
                viewport.width > 0f && viewport.height > 0f && token in capsuleSlots && token in footerScrolls
            }.minByOrNull { it.value.top }

    val topInWindow: Float? get() = topInWindow(null)

    /**
     * The painted pen/pill registers its role directly, so placement rounding cannot change which
     * clock its edge follows. Separate status rows, notices and footers keep their real clearance.
     */
    fun topInWindow(movingComposerFab: Rect?): Float? =
        bounds.minOfOrNull { (token, rect) ->
            if (composerFabObstacles[token] == true && movingComposerFab != null) movingComposerFab.top else rect.top
        }

    /** Top of the highest obstacle sharing the horizontal span [left]..[right], or null when none does. */
    fun topInColumn(
        left: Float,
        right: Float,
    ): Float? = bounds.values.filter { it.left < right && it.right > left }.minOfOrNull { it.top }

    /**
     * Changes whenever an in-route obstacle such as a notice or footer registers or leaves, but not when
     * one merely moves. The capsule glides on the floating control clock only for these appear/leave
     * steps; a moving obstacle such as the keyboard or a scrolling footer keeps carrying it frame by frame.
     */
    var obstacleGeneration: Int = 0
        private set

    /**
     * Changes whenever a pen or composer registers or leaves. Those swap with the route, where the
     * navigation handoff owns the capsule's path, so the capsule follows them without its own glide.
     */
    var routeChromeGeneration: Int = 0
        private set

    /** Registers a visible obstacle and whether its painted edge follows the composer/FAB bridge. */
    fun report(
        token: Any,
        visibleBounds: Rect,
        followsComposerFab: Boolean = false,
    ) {
        if (visibleBounds.width > 0f && visibleBounds.height > 0f) {
            if (token !in bounds) bumpGeneration(followsComposerFab)
            bounds[token] = visibleBounds
            composerFabObstacles[token] = followsComposerFab
        } else {
            remove(token)
        }
    }

    private var floatingCapsule: FloatingCapsulePlacement? by mutableStateOf(null)

    /**
     * Window bounds where the capsule is painted, or null while no floating capsule is shown. During a
     * handoff this follows the moving capsule, including a hand-back to its origin composer, and an
     * inline composer control at rest is not floating and reads null.
     */
    val floatingCapsuleBounds: Rect? get() = floatingCapsule?.painted()

    /** Written only by the shell's placement pass, so route overlays read but never steer the capsule. */
    fun reportFloatingCapsule(placement: FloatingCapsulePlacement?) {
        floatingCapsule = placement
    }

    fun remove(token: Any) {
        val followedComposerFab = composerFabObstacles.remove(token) == true
        if (bounds.remove(token) != null) bumpGeneration(followedComposerFab)
        footerViewports.remove(token)
        capsuleSlots.remove(token)
        footerScrolls.remove(token)
    }

    private fun bumpGeneration(routeChrome: Boolean) {
        if (routeChrome) routeChromeGeneration++ else obstacleGeneration++
    }
}

internal val LocalFloatingDictationAnchor = staticCompositionLocalOf<FloatingDictationAnchor?> { null }

/** Attach to the actual bottom chrome, including its IME layout, rather than guessing its height. */
@Composable
internal fun Modifier.floatingDictationAnchor(
    topInset: Dp = 0.dp,
    followsComposerFab: Boolean = false,
): Modifier {
    val insetPx = with(LocalDensity.current) { topInset.toPx() }
    val anchor = LocalFloatingDictationAnchor.current
    val current = LocalControlHandoffEndpointCurrent.current
    val token = remember(anchor) { Any() }
    DisposableEffect(anchor, token, current) {
        if (!current) anchor?.remove(token)
        onDispose { anchor?.remove(token) }
    }
    // The shell places content before its overlay. Publish during that same placement pass,
    // before the capsule reads the obstacle, including the first navigation frame.
    return if (current) {
        onPlaced { coordinates ->
            val bounds = coordinates.boundsInWindow()
            anchor?.report(
                token,
                bounds.copy(top = (bounds.top + insetPx).coerceAtMost(bounds.bottom)),
                followsComposerFab,
            )
        }
    } else {
        this
    }
}

/**
 * Where the shell placed the dictation control. [motion] and [settle] are read lazily by each reader, so
 * a handoff or settling glide animating on the frame clock moves the published bounds without re-placing
 * the shell, and overlays stacked above the capsule follow it on that same clock.
 */
internal data class FloatingCapsulePlacement(
    val placed: Rect,
    val inline: Boolean,
    val motion: MeasuredControlHandoff?,
    val rtl: Boolean,
    val settle: State<Float>? = null,
) {
    /**
     * The painted rectangle: the placed one shifted by an active handoff and the settling glide, or null
     * for an inline control at rest.
     */
    fun painted(): Rect? {
        val shift = motion?.capsuleHandoffShift(rtl)
        val glide = settle?.value ?: 0f
        return when {
            shift != null -> placed.translate(shift.x, shift.y + glide)
            inline -> null
            else -> placed.translate(0f, glide)
        }
    }
}

/**
 * The layer offset an active handoff paints the capsule at, or null while no handoff runs. Commands keep
 * their logical trailing edge while recovery text changes the container width.
 */
internal fun MeasuredControlHandoff.capsuleHandoffShift(rtl: Boolean): Offset? {
    val target = targetBounds
    val moving = renderedBounds
    if (!active || target == null || moving == null) return null
    return Offset(
        x = if (rtl) moving.left - target.left else moving.right - target.right,
        y = moving.center.y - target.center.y,
    )
}

/** Insets are consumed outside the action viewport; a short viewport scrolls the capsule slot too. */
private data class DictationFooterSpace(
    val height: Dp,
    val capsuleSlot: Dp,
    val belowPanel: Int,
)

private val LocalDictationFooterSpace = compositionLocalOf<DictationFooterSpace?> { null }

/** Vertical space the shell's measured floating dictation control occupies above bottom chrome. */
internal val LocalFloatingDictationClearance = compositionLocalOf { 0.dp }

private data class DictationContentSpace(
    val footer: DictationFooterSpace? = null,
    val floatingClearance: Dp = 0.dp,
)

/**
 * Reuses one shell-content lambda for the lifetime of the layout, updating the provided space
 * through snapshot state so only direct local readers recompose during capsule size animation.
 */
private class DictationContentSlots(
    private val content: @Composable () -> Unit,
) {
    private var lastSpace = DictationContentSpace()
    private var footer by mutableStateOf<DictationFooterSpace?>(null)
    private var floatingClearance by mutableStateOf(0.dp)
    private val slot: @Composable () -> Unit = {
        CompositionLocalProvider(
            LocalDictationFooterSpace provides footer,
            LocalFloatingDictationClearance provides floatingClearance,
            content = content,
        )
    }

    /** Updates the provided space without allocating a new subcomposition lambda. */
    fun forSpace(next: DictationContentSpace): @Composable () -> Unit {
        if (next != lastSpace) {
            lastSpace = next
            footer = next.footer
            floatingClearance = next.floatingClearance
        }
        return slot
    }
}

/**
 * Registers the complete footer. Ordinary windows scroll only overflowing actions. Short windows
 * scroll a measured empty capsule slot and the actions together, retaining every full-size target.
 * The one real capsule remains in the shell and is clipped to this viewport as the slot scrolls.
 */
@Composable
internal fun Modifier.floatingDictationFooter(): Modifier {
    val space = LocalDictationFooterSpace.current
    val anchor = LocalFloatingDictationAnchor.current
    val current = LocalControlHandoffEndpointCurrent.current
    val token = remember(anchor) { Any() }
    val scroll = rememberScrollState()
    val footerActive = current && space != null && space.capsuleSlot > 0.dp
    DisposableEffect(anchor, token, footerActive) {
        if (!footerActive) anchor?.remove(token)
        onDispose { anchor?.remove(token) }
    }
    val boundedActions =
        if (space == null) {
            Modifier
        } else {
            Modifier
                // The window below a constrained panel already accounts for this part of the bottom inset.
                .consumeWindowInsets(WindowInsets(bottom = space.belowPanel))
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .heightIn(max = space.height)
                .onPlaced {
                    if (current && space.capsuleSlot > 0.dp) {
                        anchor?.reportFooter(token, viewport = it.boundsInWindow(), scroll = scroll)
                    }
                }.verticalScroll(scroll)
                .onPlaced {
                    if (current && space.capsuleSlot > 0.dp) {
                        val origin = it.positionInWindow()
                        anchor?.reportFooter(
                            token,
                            slot = Rect(origin.x, origin.y, origin.x + it.size.width, origin.y + it.size.height),
                        )
                    }
                }.layout { measurable, constraints ->
                    val actions = measurable.measure(constraints)
                    val slot = space.capsuleSlot.roundToPx()
                    layout(actions.width, actions.height + slot) { actions.placeRelative(0, slot) }
                }
        }
    return floatingDictationAnchor().then(boundedActions)
}

@Composable
private fun rememberFloatingDictationControlSlot(
    anchor: FloatingDictationAnchor,
    control: @Composable () -> Unit,
): @Composable () -> Unit {
    val idleScroll = rememberScrollState()
    return remember(anchor, control) {
        {
            Box(
                Modifier.scrollable(
                    state = anchor.scrollingState ?: idleScroll,
                    orientation = Orientation.Vertical,
                    enabled = anchor.scrollingState != null,
                    reverseDirection = true,
                ),
            ) {
                control()
            }
        }
    }
}

/**
 * Measures the real capsule before the stable content slot. Footer owners receive its remaining
 * height in the same measure pass, so wrapped actions never spend a visible frame under the capsule.
 * No dictation state, draft, destination or route lifetime is transferred into this layout.
 */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod") // Content, capsule and clipping share one placement pass.
internal fun FloatingDictationLayout(
    anchor: FloatingDictationAnchor,
    content: @Composable () -> Unit,
    control: @Composable () -> Unit,
    inlineControl: Boolean = false,
    controlMotion: MeasuredControlHandoff? = null,
    composerFabMotion: MeasuredControlHandoff? = null,
) {
    val statusBars = WindowInsets.statusBars
    val bottomBars = WindowInsets.ime.union(WindowInsets.navigationBars)
    val window = LocalWindowInfo.current
    var rootTop by remember { mutableStateOf(0f) }
    var rootLeft by remember { mutableStateOf(0f) }
    val controlToken = remember(controlMotion) { Any() }
    val controlSlot = rememberFloatingDictationControlSlot(anchor, control)
    val contentSlots = remember(content) { DictationContentSlots(content) }
    val settle = rememberCapsuleSettle()
    SubcomposeLayout(
        modifier =
            Modifier.fillMaxSize().onPlaced {
                rootTop = it.positionInWindow().y
                rootLeft = it.positionInWindow().x
            },
    ) { constraints ->
        val bubble =
            subcompose("control", controlSlot)
                .single()
                .measure(
                    constraints.copy(
                        minWidth = 0,
                        minHeight = 0,
                        maxWidth =
                            if (inlineControl) {
                                anchor.composerControlBounds
                                    ?.width
                                    ?.roundToInt()
                                    ?.coerceIn(0, constraints.maxWidth)
                                    ?: constraints.maxWidth
                            } else {
                                constraints.maxWidth
                            },
                    ),
                ).takeIf { it.width > 0 && it.height > 0 }
        // Do not observe keyboard animation frames while dictation is idle.
        val safeTop = if (bubble != null) (statusBars.getTop(this) - rootTop).roundToInt().coerceAtLeast(0) else 0
        val below = if (bubble == null) 0 else window.spaceBelowPanel(rootTop, constraints.maxHeight)
        val fallbackInset = if (bubble == null) 0 else (bottomBars.getBottom(this) - below).coerceAtLeast(0)
        val scaledGap = floatingControlGapPx(bubble?.height ?: 0)
        val capsuleSlot = (bubble?.height ?: 0) + scaledGap
        val handingBack = inlineControl && controlMotion?.active == true && !controlMotion.entranceActive
        val safeHeight = (constraints.maxHeight - fallbackInset - safeTop).coerceAtLeast(0)
        val footerSpace = floatingDictationFooterSpace(capsuleSlot, inlineControl, safeHeight, below)
        val floatingClearance = if (!inlineControl || handingBack) capsuleSlot.toDp() else 0.dp
        val body =
            subcompose("content", contentSlots.forSpace(DictationContentSpace(footerSpace, floatingClearance)))
                .single()
                .measure(constraints)
        layout(constraints.maxWidth, constraints.maxHeight) {
            body.place(0, 0)
            if (bubble == null) {
                anchor.reportFloatingCapsule(null)
                settle.reset()
            } else {
                val inlineBounds = anchor.composerControlBounds.takeIf { inlineControl }
                val movingObstacle =
                    composerFabMotion?.renderedBounds?.takeIf { !inlineControl && controlMotion?.active != true }
                val bottom =
                    anchor.topInWindow(movingObstacle)?.minus(rootTop)?.roundToInt()
                        ?: (constraints.maxHeight - fallbackInset)
                val availableGap = (bottom - bubble.height - safeTop).coerceIn(0, scaledGap)
                val scrolling = anchor.scrollingCapsule.takeIf { footerSpace?.capsuleSlot != 0.dp }
                val x =
                    inlineBounds?.let { (it.right - rootLeft - bubble.width).roundToInt() }
                        ?: (constraints.maxWidth - bubble.width - 16.dp.roundToPx()).coerceAtLeast(0)
                val y =
                    if (scrolling != null && !inlineControl) {
                        (scrolling.first.top - rootTop).roundToInt()
                    } else {
                        inlineBounds?.let { (it.top - rootTop).roundToInt() }
                            ?: (bottom - bubble.height - availableGap).coerceAtLeast(safeTop)
                    }
                settle.update(
                    y = y,
                    generation = anchor.obstacleGeneration,
                    routeGeneration = anchor.routeChromeGeneration,
                    follow = inlineControl || scrolling != null || controlMotion?.active == true,
                )
                val owner =
                    if (inlineControl) {
                        ConversationDictationControlOwner.Composer
                    } else {
                        ConversationDictationControlOwner.Persistent
                    }
                val placed = Rect(rootLeft + x, rootTop + y, rootLeft + x + bubble.width, rootTop + y + bubble.height)
                Snapshot.withoutReadObservation {
                    controlMotion?.report(owner, controlToken, placed)
                    anchor.reportFloatingCapsule(
                        FloatingCapsulePlacement(
                            placed = placed,
                            inline = inlineControl,
                            motion = controlMotion,
                            rtl = layoutDirection == LayoutDirection.Rtl,
                            settle = settle.painted,
                        ),
                    )
                }
                val localClip =
                    scrolling?.takeUnless { inlineControl }?.second?.translate(-rootLeft - x, -rootTop - y)
                bubble.placeWithLayer(x, y) {
                    val glide = settle.painted.value
                    translationY = glide
                    controlMotion?.capsuleHandoffShift(layoutDirection == LayoutDirection.Rtl)?.let { shift ->
                        translationX = shift.x
                        translationY = shift.y + glide
                    }
                    if (localClip != null) {
                        clip = true
                        val fixedClip = localClip.translate(-translationX, -translationY)
                        shape = GenericShape { _, _ -> addRect(fixedClip) }
                    }
                }
            }
        }
    }
}

/** Bottom insets are measured from the window edge, which may be beyond this panel. */
private fun WindowInfo.spaceBelowPanel(
    top: Float,
    height: Int,
): Int = (containerSize.height - top.roundToInt() - height).coerceAtLeast(0)

private fun Density.floatingDictationFooterSpace(
    capsuleSlot: Int,
    inlineControl: Boolean,
    available: Int,
    belowPanel: Int,
): DictationFooterSpace? =
    capsuleSlot.takeIf { it > 0 && !inlineControl }?.let { slot ->
        if (available < slot + 48.dp.roundToPx()) {
            DictationFooterSpace(available.toDp(), slot.toDp(), belowPanel)
        } else {
            DictationFooterSpace((available - slot).toDp(), 0.dp, belowPanel)
        }
    }
