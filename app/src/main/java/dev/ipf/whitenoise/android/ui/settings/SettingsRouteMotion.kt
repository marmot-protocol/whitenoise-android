package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.LocalSettingsRouteLayerLive
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphCard
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphColors
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphResume
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.surfaceMorphInk
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutBlocker
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlin.math.roundToInt

/** Navigation hierarchy supplies direction; peer destinations use the forward treatment. */
internal fun settingsRouteDirection(
    previousDepth: Int,
    nextDepth: Int,
): Int = if (nextDepth < previousDepth) -1 else 1

/** Derives nested depth from the same parent relation used by Back. */
internal fun settingsDetailDepth(detail: SettingsDetail?): Int {
    if (detail == null) return 0
    return 1 + settingsDetailDepth(settingsDetailParent(detail))
}

private class SettingsMotionHistory<T>(
    var target: T,
    var depth: Int,
) {
    /** The last route clock and whether it drove the top-level container, for a mid-flight reversal. */
    var progress: Animatable<Float, AnimationVector1D>? = null
    var containerLeg = false

    /** Whether the last top-level leg was a close that drew no Settings picture. */
    var pictureless = false

    /** The last top-level leg's direction and the Settings ink it continued from, for the next reversal. */
    var opening = true
    var resume: SurfaceMorphResume? = null

    @Suppress("LongParameterList")
    fun record(
        target: T,
        depth: Int,
        progress: Animatable<Float, AnimationVector1D>,
        containerLeg: Boolean,
        pictureless: Boolean,
        opening: Boolean,
        resume: SurfaceMorphResume?,
    ) {
        this.target = target
        this.depth = depth
        this.progress = progress
        this.containerLeg = containerLeg
        this.pictureless = pictureless
        this.opening = opening
        this.resume = resume
    }
}

/**
 * Slide the opaque destination's draw layer. The old route is disposed immediately: it cannot keep
 * Back handlers, editable state, focus, or protected pixels alive during an exit animation. The
 * exceptions are the top-level pair: closing Settings briefly draws an inert picture of its last
 * frame (see [settingsBubbleMotion]), and opening it keeps Chats composed, live but inert (no input,
 * semantics or Back), beneath the arriving page until the open settles. Chats is never
 * captured. Other hosts keep the content call outside a route key, which preserves the existing
 * screen/state ownership semantics. First composition (including a direct privacy-sensitive route)
 * is settled, never a delayed reveal.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList", "LongMethod", "CyclomaticComplexMethod")
internal fun <T> SettingsRouteMotion(
    target: T,
    depth: Int,
    ownerKey: Any?,
    suppressMotion: Boolean = false,
    contentVisible: Boolean = true,
    animationsEnabled: Boolean = rememberSystemAnimationsEnabled(),
    topLevelBubble: Boolean = false,
    cardMorph: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    if (!contentVisible) return
    val parent = LocalSettingsCardMorph.current
    val needsBubbleCards = (topLevelBubble && depth == 1) || (LocalSettingsNeedsBubbleCards.current && depth == 0)
    val morph = if (cardMorph) remember(ownerKey, parent) { SettingsCardMorph(true, parent) } else null
    val motion = animationsEnabled && !suppressMotion
    val history = remember(ownerKey) { SettingsMotionHistory(target, depth) }
    val previousDepth = remember(ownerKey, target) { history.depth }
    val previousTarget = remember(ownerKey, target) { history.target }
    val forward = depth >= previousDepth
    SideEffect {
        history.target = target
        history.depth = depth
        morph?.recordRouteSnapshot = topLevelBubble && depth == 1 && animationsEnabled
    }
    ObserveSettingsChildBusy(parent, morph, depth)
    // The top-level pair moves only the Home pen into the lowest visible Settings group.
    val topLevelPair = topLevelBubble && morph?.page != null && usesSettingsBubble(previousDepth, depth)
    // Read before the mounted Settings page clears the leaving groups.
    val leavingCards = remember(ownerKey, target) { morph?.page?.bubbleCards().orEmpty() }
    // Chats stays live beneath the arriving Settings page, until the open settles.
    val opened = remember(ownerKey, target) { mutableStateOf(false) }
    val animatedOpen = topLevelBubble && motion && forward
    val underlay = previousTarget.takeIf { animatedOpen && it != target && usesSettingsBubble(previousDepth, depth) }
    val (morphing, morphHost) =
        rememberSettingsCardMorphHost(
            morph,
            target,
            ownerKey,
            motion && !topLevelPair,
            forward,
            captureContent = !topLevelBubble || depth > 0,
        )
    val hostModifier =
        Modifier.fillMaxSize().then(morphHost).then(
            // The existing route clock owns block contraction and exclusive entry; unmeasured entries settle directly.
            rememberRouteMotionModifier(
                target = target,
                depth = depth,
                ownerKey = ownerKey,
                suppressMotion = suppressMotion || morphing || (morph?.page != null && !topLevelPair),
                animationsEnabled = animationsEnabled,
                topLevelBubble = topLevelBubble,
                snapshot = morph?.routeSnapshot,
                recording = remember(morph) { { morph?.recording != false } },
                container =
                    SettingsContainerRouteHooks(
                        onSettled = { opened.value = true },
                        cards = { if (forward) morph?.page?.bubbleCards().orEmpty() else leavingCards },
                        handoff = morph?.topLevel,
                        morph = morph,
                    ),
            ),
        )
    if (!topLevelBubble) {
        settingsSingleRouteLayer(hostModifier, morph, needsBubbleCards) { content(target) }
        return
    }
    SettingsTopLevelRouteLayers(
        target = target,
        underlay = underlay?.takeUnless { opened.value },
        hostModifier = hostModifier,
        morph = morph,
        needsBubbleCards = needsBubbleCards,
        content = content,
    )
}

/** Single-layer route host providing morph and bubble-card policy to its mounted destination. */
@Composable
private fun settingsSingleRouteLayer(
    hostModifier: Modifier,
    morph: SettingsCardMorph?,
    needsBubbleCards: Boolean,
    content: @Composable () -> Unit,
) {
    Box(hostModifier) {
        CompositionLocalProvider(
            LocalSettingsCardMorph provides morph,
            LocalSettingsNeedsBubbleCards provides needsBubbleCards,
        ) {
            SideEffect { morph?.page?.invalidateSettledCapture() }
            content()
        }
    }
}

/**
 * The top-level pair's route layers, each keyed by its route so Chats keeps its composition while it
 * stays beneath the opening Settings page. The [underlay] draws live but takes no pointer, key or
 * IME input, semantics, focus or Back: focus held inside it is cleared (closing the keyboard), focus
 * cannot enter it, and its handlers see an inert dispatcher until it is the [target] again.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun <T> SettingsTopLevelRouteLayers(
    target: T,
    underlay: T?,
    hostModifier: Modifier,
    morph: SettingsCardMorph?,
    needsBubbleCards: Boolean,
    content: @Composable (T) -> Unit,
) {
    val back = LocalOnBackPressedDispatcherOwner.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val inertBack =
        remember(lifecycleOwner) {
            object : OnBackPressedDispatcherOwner {
                override val onBackPressedDispatcher = OnBackPressedDispatcher()
                override val lifecycle: Lifecycle get() = lifecycleOwner.lifecycle
            }
        }
    val layers = if (underlay != null) listOf(underlay, target) else listOf(target)
    Box(Modifier.fillMaxSize()) {
        layers.forEach { layer ->
            key(layer) {
                val live = layer == target
                // Keys reach shortcuts before this layer's input gate, so an inert underlay withdraws its own.
                if (!live) HardwareShortcutBlocker(chatsOnly = true)
                val focused = remember { mutableStateOf(false) }
                if (!live && focused.value) SideEffect { focusManager.clearFocus(force = true) }
                val layerModifier = if (live) hostModifier else Modifier.fillMaxSize().settingsTransitionInputGate(true)
                Box(layerModifier.settingsRouteFocusLayer(live) { focused.value = it }) {
                    CompositionLocalProvider(
                        LocalSettingsCardMorph provides morph,
                        LocalSettingsNeedsBubbleCards provides (needsBubbleCards && live),
                        LocalSettingsRouteLayerLive provides live,
                        LocalOnBackPressedDispatcherOwner provides (back?.takeIf { live } ?: inertBack),
                    ) {
                        if (live) SideEffect { morph?.page?.invalidateSettledCapture() }
                        content(layer)
                    }
                }
            }
        }
    }
}

/** Reports nested subscreen or active child morph state to an enclosing top-level route host. */
@Composable
@Suppress("FunctionNaming")
private fun ObserveSettingsChildBusy(
    parent: SettingsCardMorph?,
    morph: SettingsCardMorph?,
    depth: Int,
) {
    if (parent == null) return
    val currentDepth = rememberUpdatedState(depth)
    DisposableEffect(parent, morph) {
        val read = { currentDepth.value > 0 || morph?.animating == true }
        parent.childBusy = read
        onDispose { if (parent.childBusy === read) parent.childBusy = null }
    }
}

/**
 * The top-level pair uses live Settings [cards] while opening and their last measured geometry while
 * closing. The live Home pen comes from [handoff].
 */
internal class SettingsContainerRouteHooks(
    val onSettled: () -> Unit = {},
    val cards: () -> List<SurfaceMorphCard> = { emptyList() },
    val handoff: SettingsTopLevelHandoff? = null,
    val morph: SettingsCardMorph? = null,
)

private fun settingsSnapshotPolicy(
    recording: () -> Boolean,
    morph: SettingsCardMorph?,
): SettingsSnapshotPolicy =
    SettingsSnapshotPolicy(
        recording = recording,
        busy = { morph?.childBusy?.invoke() == true || morph?.animating == true },
        peekInputs = { morph?.page?.peekCaptureInputs() },
        atRest = { inputs -> morph?.page?.capturesAtRest(inputs) != false },
    )

/**
 * A single destination draw layer for route hosts with existing early-return rendering. The
 * top-level pair draws the measured Home pen and a purgeable Settings frame, recorded only while
 * [recording] allows it.
 */
@Composable
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
internal fun <T> rememberRouteMotionModifier(
    target: T,
    depth: Int,
    ownerKey: Any?,
    suppressMotion: Boolean = false,
    animationsEnabled: Boolean = rememberSystemAnimationsEnabled(),
    topLevelBubble: Boolean = false,
    snapshot: SettingsCardSnapshot? = null,
    recording: () -> Boolean = { true },
    container: SettingsContainerRouteHooks = SettingsContainerRouteHooks(),
): Modifier {
    val hooks by rememberUpdatedState(container)
    val history = remember(ownerKey) { SettingsMotionHistory(target, depth) }
    val ownSnapshot = remember(ownerKey) { SettingsCardSnapshot() }
    val frame = snapshot ?: ownSnapshot
    val host = remember(ownerKey) { mutableStateOf(Rect.Zero) }
    val view = LocalView.current
    val layoutDirection = LocalLayoutDirection.current
    val previousDepth = remember(ownerKey, target) { history.depth }
    val logicalDirection = settingsRouteDirection(previousDepth, depth)
    val bubble = topLevelBubble && usesSettingsBubble(previousDepth, depth)
    val opening = logicalDirection > 0
    val direction = if (layoutDirection == LayoutDirection.Rtl) -logicalDirection else logicalDirection
    val motion = animationsEnabled && !suppressMotion
    val interrupted =
        remember(ownerKey, target) { bubble && history.containerLeg && (history.progress?.value ?: 1f) < 1f }
    val progress =
        remember(ownerKey, target, motion) {
            val changed = motion && history.target != target
            // Reversing the bubble mid-flight resumes from the presence it is drawing, not from rest.
            val previous = history.progress?.takeIf { interrupted }
            Animatable(if (!changed) 1f else previous?.let { 1f - it.value } ?: 0f)
        }
    // Taken as Chats composes, before its own secure hold purges the host's pictures: the frame shows
    // only unprotected Settings (holds stop recording and purge it) and is drawn under the Chats flag.
    // Only an animated close keeps it, and only until that close settles.
    val closingPicture =
        remember(ownerKey, target, motion) {
            arrayOf(frame.picture.takeIf { bubble && !opening && motion && animationsEnabled && recording() })
        }
    // A reversal continues the Settings ink drawn at the turn: none after a close that drew no picture.
    val resume =
        remember(ownerKey, target, motion) {
            history.progress?.takeIf { bubble && interrupted && motion }?.let { old ->
                val presence = if (history.opening) old.value else 1f - old.value
                val ink = if (history.pictureless) 0f else surfaceMorphInk(presence, history.opening, history.resume)
                SurfaceMorphResume(presence, ink)
            }
        }
    val pictureless = bubble && !opening && closingPicture[0] == null
    SideEffect {
        history.record(target, depth, progress, bubble, pictureless, opening, resume)
    }
    LaunchedEffect(progress) {
        if (depth == 1) frame.settled = false
        runRouteMotion(progress, motion, opening)
        closingPicture[0] = null
        hooks.onSettled()
        // A kept Settings frame is only valid while top-level Settings stays shown.
        if (depth != 1) frame.invalidate()
    }
    val snapshotPolicy = remember(recording, container.morph) { settingsSnapshotPolicy(recording, container.morph) }
    val travel = with(LocalDensity.current) { SettingsRouteSlideTravel.toPx() }
    // Draw the themed backplate outside the translated child layer. Moving a whole opaque page
    // otherwise exposes the Activity window behind its vacated edge, including in AMOLED mode.
    val backplate = MaterialTheme.colorScheme.background
    // Capture the same host bounds while recording Settings and while drawing the close.
    val trackHost = Modifier.onGloballyPositioned { host.value = it.motionBoundsOnScreen(view) }
    if (bubble) {
        // Settings pages rest on surfaceContainerLow; the bubble's backplate is that page surface.
        val scheme = MaterialTheme.colorScheme
        val pen = painterResource(R.drawable.ic_edit)
        val colors = SurfaceMorphColors(scheme.surfaceContainerLow, scheme.outlineVariant, pen, scheme.onSurface)
        val leavingHost = remember(ownerKey, target) { host.value }
        val geometryCurrent = { opening || host.value == leavingHost }
        val landing = { hooks.handoff?.takeIf { geometryCurrent() }?.bubble(host.value, hooks.cards()) }
        SideEffect {
            hooks.handoff?.hidePen = { motion && progress.value < 1f && landing() != null }
        }
        return trackHost
            .settingsBubbleMotion(
                opening = opening,
                progress = { progress.value },
                animating = { motion && progress.value < 1f },
                colors = colors,
                snapshot = frame.takeIf { animationsEnabled },
                closingPicture = { closingPicture[0].takeIf { geometryCurrent() } },
                landing = landing,
                snapshotPolicy = snapshotPolicy,
                resume = resume,
            )
    }
    val recorder =
        if (topLevelBubble && depth == 1 && animationsEnabled) {
            // Refresh the close frame after deeper routes return without the bubble motion.
            trackHost.recordSettingsCard(frame, { progress.value >= 1f }, snapshotPolicy)
        } else {
            Modifier
        }
    return recorder.settingsSlide(motion, { progress.value }, backplate, direction * travel)
}

private suspend fun runRouteMotion(
    progress: Animatable<Float, *>,
    motion: Boolean,
    opening: Boolean,
) {
    if (motion) {
        val millis = if (opening) SETTINGS_BUBBLE_OPEN_MILLIS else SETTINGS_BUBBLE_CLOSE_MILLIS
        val easing = if (opening) SettingsBubbleOpenEasing else SettingsBubbleCloseEasing
        // A resumed reversal covers only the remaining distance, at the same speed.
        val remaining = (millis * (1f - progress.value)).roundToInt().coerceAtLeast(1)
        progress.animateTo(1f, tween(remaining, easing = easing))
    } else {
        progress.snapTo(1f)
    }
}

/** Slides the page in from [travel] px while a themed backplate covers the vacated edge. */
private fun Modifier.settingsSlide(
    motion: Boolean,
    progress: () -> Float,
    backplate: Color,
    travel: Float,
): Modifier =
    drawBehind {
        if (motion && progress() < 1f) drawRect(backplate)
    }.graphicsLayer {
        val remaining = if (motion) 1f - progress() else 0f
        translationX = travel * remaining
    }

/** Groups a route layer's focus, reports whether it holds focus, and keeps focus out of it unless [live]. */
private fun Modifier.settingsRouteFocusLayer(
    live: Boolean,
    onFocus: (Boolean) -> Unit,
): Modifier =
    focusProperties { if (!live) onEnter = { cancelFocusChange() } }
        .onFocusChanged { onFocus(it.hasFocus) }
        .focusGroup()
