package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlinx.coroutines.CoroutineScope
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val CHAT_FOLDER_TRANSITION_MILLIS = APP_MOTION_OPEN_MILLIS
internal val ChatFolderTransitionEasing: Easing = FastOutSlowInEasing
internal val ChatFolderSwipeSettleEasing: Easing = LinearOutSlowInEasing
private val CHAT_FOLDER_FALLBACK_SLIDE = 36.dp
private val CHAT_FOLDER_PAGE_GUTTER = 16.dp

/**
 * Resolves the display index of [selectedFolderId] in [chips], matching [ChatFolderPills] order so
 * horizontal folder transitions always slide in the same direction as the folder strip.
 */
internal fun chatFolderSelectedIndex(
    chips: List<ChatFolderChipModel>,
    selectedFolderId: String?,
): Int {
    val home = chips.firstOrNull { it.unfilteredHome }
    val showRoot = home == null
    return if (selectedFolderId == null) {
        if (showRoot) 0 else chips.indexOf(home)
    } else {
        chips.indexOfFirst { it.folderId == selectedFolderId } + if (showRoot) 1 else 0
    }.coerceAtLeast(0)
}

/** Normalizes `null` and an explicit unfiltered home folder ID onto one stable transition key. */
internal fun chatFolderTransitionKey(
    chips: List<ChatFolderChipModel>,
    selectedFolderId: String?,
): String? {
    val homeId = chips.firstOrNull { it.unfilteredHome }?.folderId
    return if (selectedFolderId == null && homeId != null) homeId else selectedFolderId
}

/** Physical horizontal slide direction (`+1` right-to-left enter, `-1` left-to-right enter), RTL-mirrored. */
internal fun chatFolderSwitchDirection(
    previousIndex: Int,
    nextIndex: Int,
    layoutDirection: LayoutDirection,
): Int {
    val logical = if (nextIndex >= previousIndex) 1 else -1
    return if (layoutDirection == LayoutDirection.Rtl) -logical else logical
}

/** Draw-phase horizontal offsets for the departing snapshot and entering destination folder. */
internal data class ChatFolderSlideOffsets(
    val outgoingX: Float,
    val incomingX: Float,
)

/**
 * Computes edge-to-edge horizontal push offsets for [progress] (`0f..1f`). When no departing layer
 * is available, falls back to a bounded directional glide so first-frame entrances stay subtle.
 */
@Suppress("LongParameterList")
internal fun chatFolderSlideOffsets(
    progress: Float,
    widthPx: Float,
    physicalDirection: Int,
    hasDepartingSnapshot: Boolean,
    fallbackSlidePx: Float = widthPx,
    gutterPx: Float = 0f,
): ChatFolderSlideOffsets {
    val p = progress.coerceIn(0f, 1f)
    val span =
        if (hasDepartingSnapshot) {
            widthPx + gutterPx.coerceAtLeast(0f)
        } else {
            minOf(widthPx, fallbackSlidePx)
        }
    val sign = if (physicalDirection >= 0) 1f else -1f
    val incomingX = span * sign * (1f - p)
    val outgoingX = if (hasDepartingSnapshot) -span * sign * p else 0f
    return ChatFolderSlideOffsets(outgoingX = outgoingX, incomingX = incomingX)
}

/** Remembers one [ChatFolderSwipeState] scoped to the active unlocked account owner. */
@Composable
internal fun rememberChatFolderSwipeState(owner: Any): ChatFolderSwipeState = remember(owner) { ChatFolderSwipeState() }

/**
 * Holds the dual GPU-layer transition state for switching between chat folders within one unlocked
 * account. The departing layer is purely draw-phase (never interactive) and is cleared immediately
 * on settle, account/runtime change, app lock, sign-out, wipe, or disabled system motion.
 */
@Stable
internal class ChatFolderTransitionState(
    initialFolderKey: String?,
    initialIndex: Int,
) {
    internal var committedFolderKey: String? = initialFolderKey
    internal var committedIndex: Int = initialIndex
    internal var departingFolderKey: String? = null
    internal var activeSlot: Int = 0
    internal var departingSlot: Int? = null
    internal var hasRecordedActive: Boolean = false
    internal var logicalDirection: Int = 1
    internal var pendingStartProgress: Float? = null
    internal var pendingSwitch: Boolean = false
    internal val progress = Animatable(1f)

    /** Synchronously updates layer slots on folder change before Frame 0 draws, avoiding a 1-frame flash. */
    internal fun syncFolder(
        folderKey: String?,
        folderIndex: Int,
        animationsEnabled: Boolean,
        allowed: Boolean,
        seededStartProgress: Float? = null,
    ) {
        if (!animationsEnabled || !allowed) {
            clear(folderKey, folderIndex)
            return
        }
        if (folderKey == committedFolderKey) {
            committedIndex = folderIndex
            return
        }
        val currentProgress = currentProgress()
        val isMidFlightReversal =
            departingSlot != null &&
                currentProgress < 1f &&
                folderKey == departingFolderKey
        if (isMidFlightReversal) {
            val previousDeparting = requireNotNull(departingSlot)
            departingSlot = activeSlot
            departingFolderKey = committedFolderKey
            activeSlot = previousDeparting
            logicalDirection = -logicalDirection
            pendingStartProgress = (1f - currentProgress).coerceIn(0f, 1f)
        } else {
            logicalDirection = if (folderIndex >= committedIndex) 1 else -1
            if (hasRecordedActive) {
                departingSlot = activeSlot
                departingFolderKey = committedFolderKey
                activeSlot = 1 - activeSlot
            } else {
                departingSlot = null
                departingFolderKey = null
            }
            pendingStartProgress = (seededStartProgress ?: 0f).coerceIn(0f, CHAT_FOLDER_MAX_SEED_PROGRESS)
        }
        hasRecordedActive = false
        committedFolderKey = folderKey
        committedIndex = folderIndex
        pendingSwitch = true
    }

    /** Returns the live transition progress (`0f..1f`), including synchronous Frame 0 before effects run. */
    internal fun currentProgress(): Float {
        val raw = if (pendingSwitch) pendingStartProgress ?: 0f else progress.value
        return raw.coerceIn(0f, 1f)
    }

    /** Clears all departing visual state so no previous folder survives past settle or security boundaries. */
    internal fun clear(
        folderKey: String? = committedFolderKey,
        folderIndex: Int = committedIndex,
    ) {
        committedFolderKey = folderKey
        committedIndex = folderIndex
        departingFolderKey = null
        departingSlot = null
        hasRecordedActive = false
        pendingStartProgress = null
        pendingSwitch = false
    }

    /** Marks an in-flight switch complete and drops the departing snapshot reference. */
    internal fun finishTransition() {
        departingSlot = null
        departingFolderKey = null
        pendingStartProgress = null
        pendingSwitch = false
    }
}

/** Convenience overload deriving the unlocked account owner boundary from [appState]. */
@Composable
@Suppress("LongParameterList")
internal fun rememberChatFolderTransition(
    appState: WhiteNoiseAppState,
    folderId: String?,
    chips: List<ChatFolderChipModel>,
    swipeState: ChatFolderSwipeState? = null,
    swipeEnabled: Boolean = false,
    onSelectFolder: ((String?) -> Unit)? = null,
): Modifier =
    rememberChatFolderTransition(
        owner = appState.activeAccountRef to appState.runtimeGeneration,
        folderId = folderId,
        chips = chips,
        allowed =
            appState.activeAccountRef != null &&
                !appState.appLock.screenVisible &&
                !appState.signOutInProgress &&
                !appState.wipeInProgress,
        swipeState = swipeState,
        swipeEnabled = swipeEnabled,
        onSelectFolder = onSelectFolder,
    )

/**
 * Returns a draw-phase modifier that animates switching between chat folders (populated or empty)
 * with a directional edge-to-edge horizontal slide synchronized with the folder pill strip, and
 * optionally accepts interactive 1:1 horizontal finger swipes across the chat list.
 */
@Composable
@Suppress("LongParameterList")
internal fun rememberChatFolderTransition(
    owner: Any,
    folderId: String?,
    chips: List<ChatFolderChipModel>,
    allowed: Boolean = true,
    swipeState: ChatFolderSwipeState? = null,
    swipeEnabled: Boolean = false,
    onSelectFolder: ((String?) -> Unit)? = null,
): Modifier {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val layoutDirection = LocalLayoutDirection.current
    val density = LocalDensity.current
    val fallbackSlidePx = with(density) { CHAT_FOLDER_FALLBACK_SLIDE.toPx() }
    val pageGutterPx = with(density) { CHAT_FOLDER_PAGE_GUTTER.toPx() }
    val folderKey = chatFolderTransitionKey(chips, folderId)
    val folderIndex = chatFolderSelectedIndex(chips, folderId)
    val sequence = remember(chips) { chatFolderSequence(chips) }
    val state = remember(owner) { ChatFolderTransitionState(folderKey, folderIndex) }
    val layer0 = key(owner) { rememberGraphicsLayer() }
    val layer1 = key(owner) { rememberGraphicsLayer() }
    swipeState?.bodyProgressProvider = state::currentProgress
    state.syncFolder(folderKey, folderIndex, animationsEnabled, allowed, swipeState?.consumeTransitionSeed(folderKey))

    LaunchedEffect(owner, folderKey, animationsEnabled, allowed) {
        if (!animationsEnabled || !allowed) {
            swipeState?.clearAll()
            state.clear(folderKey, folderIndex)
            state.progress.snapTo(1f)
            return@LaunchedEffect
        }
        val start = state.pendingStartProgress ?: return@LaunchedEffect
        state.pendingSwitch = false
        state.pendingStartProgress = null
        state.progress.snapTo(start)
        val duration = (CHAT_FOLDER_TRANSITION_MILLIS * (1f - start).coerceIn(0f, 1f)).roundToInt().coerceAtLeast(1)
        val easing = if (start > 0f) ChatFolderSwipeSettleEasing else ChatFolderTransitionEasing
        try {
            state.progress.animateTo(1f, tween(duration, easing = easing))
        } finally {
            if (!state.pendingSwitch) state.finishTransition()
        }
    }

    val swipeModifier =
        rememberChatFolderSwipeModifier(
            swipeState = swipeState,
            sequence = sequence,
            folderIndex = folderIndex,
            layoutDirection = layoutDirection,
            pageGutterPx = pageGutterPx,
            isSettled = { state.currentProgress() >= 1f },
            swipeEnabled = swipeEnabled,
            animationsEnabled = animationsEnabled,
            allowed = allowed,
            onSelectFolder = onSelectFolder,
        )

    return swipeModifier.chatFolderTransitionDraw(
        state = state,
        swipeState = swipeState,
        layer0 = layer0,
        layer1 = layer1,
        enabled = animationsEnabled && allowed,
        layoutDirection = layoutDirection,
        fallbackSlidePx = fallbackSlidePx,
        pageGutterPx = pageGutterPx,
    )
}

@Composable
@Suppress("LongParameterList")
private fun rememberChatFolderSwipeModifier(
    swipeState: ChatFolderSwipeState?,
    sequence: List<ChatFolderSwipeSlot>,
    folderIndex: Int,
    layoutDirection: LayoutDirection,
    pageGutterPx: Float,
    isSettled: () -> Boolean,
    swipeEnabled: Boolean,
    animationsEnabled: Boolean,
    allowed: Boolean,
    onSelectFolder: ((String?) -> Unit)?,
): Modifier {
    if (swipeState == null) return Modifier
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val latestSequence by rememberUpdatedState(sequence)
    val latestIndex by rememberUpdatedState(folderIndex)
    val latestLayoutDirection by rememberUpdatedState(layoutDirection)
    val effectiveOnSelect = onSelectFolder ?: swipeState.hostOnSelect
    val latestOnSelect by rememberUpdatedState(effectiveOnSelect)
    val swipeActive =
        (swipeEnabled || swipeState.hostSwipeEnabled) &&
            effectiveOnSelect != null &&
            animationsEnabled &&
            allowed &&
            sequence.size >= 2
    val latestSwipeActive by rememberUpdatedState(swipeActive)
    LaunchedEffect(swipeState, swipeActive) { if (!swipeActive) swipeState.clearAll() }
    return Modifier.chatFolderHorizontalSwipe(
        swipeState = swipeState,
        scope = scope,
        enabled = { latestSwipeActive && isSettled() },
        sequence = { latestSequence },
        currentIndex = { latestIndex },
        layoutDirection = { latestLayoutDirection },
        pageGutterPx = pageGutterPx,
        edgeExclusionPx = with(density) { CHAT_FOLDER_SWIPE_EDGE_EXCLUSION.toPx() },
        boundaryMaxPx = with(density) { CHAT_FOLDER_SWIPE_BOUNDARY_MAX.toPx() },
        flingVelocityPx = with(density) { CHAT_FOLDER_SWIPE_FLING_VELOCITY.toPx() },
        onCommit = { (swipeState.avatarSelect ?: latestOnSelect)?.invoke(it) },
    )
}

/** Captures horizontal-dominant drags outside screen edges to scrub adjacent folders 1:1 with the finger. */
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
private fun Modifier.chatFolderHorizontalSwipe(
    swipeState: ChatFolderSwipeState,
    scope: CoroutineScope,
    enabled: () -> Boolean,
    sequence: () -> List<ChatFolderSwipeSlot>,
    currentIndex: () -> Int,
    layoutDirection: () -> LayoutDirection,
    pageGutterPx: Float,
    edgeExclusionPx: Float,
    boundaryMaxPx: Float,
    flingVelocityPx: Float,
    onCommit: (String?) -> Unit,
): Modifier =
    pointerInput(swipeState, pageGutterPx, edgeExclusionPx, boundaryMaxPx, flingVelocityPx) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val widthPx = size.width.toFloat()
            val insideHorizontalSafeZone =
                widthPx > 0f && down.position.x >= edgeExclusionPx && down.position.x <= widthPx - edgeExclusionPx
            if (!enabled() || !insideHorizontalSafeZone) return@awaitEachGesture
            val pointerId = down.id
            var totalDx = 0f
            var totalDy = 0f
            var lockedHorizontal = false
            var lockedOriginPillKey: String? = null
            var lockedPrevPillKey: String? = null
            var lockedNextPillKey: String? = null
            var settledByRelease = false
            var tracking = true
            val velocityTracker = VelocityTracker()
            velocityTracker.addPosition(down.uptimeMillis, down.position)
            try {
                while (tracking) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == pointerId }
                    if (change == null) {
                        if (lockedHorizontal) swipeState.animateBack(scope)
                        settledByRelease = true
                        tracking = false
                    } else if (!change.pressed) {
                        if (lockedHorizontal) {
                            val slots = sequence()
                            val idx = currentIndex()
                            val adjacencyIntact =
                                slots.getOrNull(idx)?.pillKey == lockedOriginPillKey &&
                                    slots.getOrNull(idx - 1)?.pillKey == lockedPrevPillKey &&
                                    slots.getOrNull(idx + 1)?.pillKey == lockedNextPillKey
                            val neighbor =
                                if (!change.isConsumed && enabled() && adjacencyIntact) {
                                    chatFolderSwipeNeighbor(slots, idx, totalDx, layoutDirection())
                                } else {
                                    null
                                }
                            val vx = velocityTracker.calculateVelocity().x
                            val fastFling = abs(vx) >= flingVelocityPx && vx * totalDx > 0f
                            val farEnough = abs(totalDx) >= widthPx * CHAT_FOLDER_SWIPE_COMMIT_FRACTION
                            if (neighbor != null && (farEnough || fastFling)) {
                                val seed = (abs(swipeState.dragOffsetPx) / (widthPx + pageGutterPx)).coerceIn(0f, 1f)
                                swipeState.commitTo(neighbor.transitionKey, seed, scope)
                                onCommit(neighbor.folderId)
                            } else {
                                swipeState.animateBack(scope)
                            }
                        }
                        settledByRelease = true
                        tracking = false
                    } else if (change.isConsumed || !enabled()) {
                        if (lockedHorizontal) swipeState.animateBack(scope)
                        settledByRelease = true
                        tracking = false
                    } else {
                        val delta = change.positionChange()
                        totalDx += delta.x
                        totalDy += delta.y
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        if (!lockedHorizontal && abs(totalDy) > touchSlop && abs(totalDy) >= abs(totalDx)) {
                            tracking = false
                        } else {
                            if (!lockedHorizontal &&
                                abs(totalDx) > touchSlop &&
                                abs(totalDx) > abs(totalDy) * CHAT_FOLDER_SWIPE_AXIS_RATIO
                            ) {
                                val slots = sequence()
                                val idx = currentIndex()
                                lockedHorizontal = true
                                lockedOriginPillKey = slots.getOrNull(idx)?.pillKey
                                lockedPrevPillKey = slots.getOrNull(idx - 1)?.pillKey
                                lockedNextPillKey = slots.getOrNull(idx + 1)?.pillKey
                            }
                            if (lockedHorizontal) {
                                change.consume()
                                val slots = sequence()
                                val idx = currentIndex()
                                val currentSlot = slots.getOrNull(idx)
                                val adjacencyIntact =
                                    currentSlot != null &&
                                        currentSlot.pillKey == lockedOriginPillKey &&
                                        slots.getOrNull(idx - 1)?.pillKey == lockedPrevPillKey &&
                                        slots.getOrNull(idx + 1)?.pillKey == lockedNextPillKey
                                if (!adjacencyIntact) {
                                    swipeState.animateBack(scope)
                                    settledByRelease = true
                                    tracking = false
                                } else {
                                    val neighbor = chatFolderSwipeNeighbor(slots, idx, totalDx, layoutDirection())
                                    if (neighbor != null) {
                                        val clampedDx = totalDx.coerceIn(-widthPx, widthPx)
                                        val pillFraction = (abs(clampedDx) / widthPx).coerceIn(0f, 1f)
                                        swipeState.updateDrag(
                                            clampedDx,
                                            requireNotNull(currentSlot).pillKey,
                                            neighbor.pillKey,
                                            pillFraction,
                                        )
                                    } else {
                                        val bounce = chatFolderRubberBandOffset(totalDx, boundaryMaxPx)
                                        swipeState.updateDrag(bounce, null, null, 0f)
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                if (lockedHorizontal && !settledByRelease) swipeState.clearScrub()
            }
        }
    }

/** Records the live folder into its active GPU layer and composites the departing/entering horizontal slide. */
@Suppress("LongParameterList")
private fun Modifier.chatFolderTransitionDraw(
    state: ChatFolderTransitionState,
    swipeState: ChatFolderSwipeState?,
    layer0: GraphicsLayer,
    layer1: GraphicsLayer,
    enabled: Boolean,
    layoutDirection: LayoutDirection,
    fallbackSlidePx: Float,
    pageGutterPx: Float,
): Modifier =
    clipToBounds().drawWithContent {
        if (!enabled) {
            drawContent()
            return@drawWithContent
        }
        val activeLayer = if (state.activeSlot == 0) layer0 else layer1
        val departingLayer = state.departingSlot?.let { slot -> if (slot == 0) layer0 else layer1 }
        activeLayer.record { this@drawWithContent.drawContent() }
        state.hasRecordedActive = true
        val p = state.currentProgress()
        if (p >= 1f) {
            val dragX = swipeState?.dragOffsetPx ?: 0f
            if (dragX != 0f) {
                translate(left = dragX) { drawLayer(activeLayer) }
            } else {
                drawLayer(activeLayer)
            }
            return@drawWithContent
        }
        val physicalDirection =
            if (layoutDirection == LayoutDirection.Rtl) -state.logicalDirection else state.logicalDirection
        val offsets =
            chatFolderSlideOffsets(
                progress = p,
                widthPx = size.width,
                physicalDirection = physicalDirection,
                hasDepartingSnapshot = departingLayer != null,
                fallbackSlidePx = fallbackSlidePx,
                gutterPx = pageGutterPx,
            )
        if (departingLayer != null) {
            translate(left = offsets.outgoingX) { drawLayer(departingLayer) }
        }
        translate(left = offsets.incomingX) { drawLayer(activeLayer) }
    }
