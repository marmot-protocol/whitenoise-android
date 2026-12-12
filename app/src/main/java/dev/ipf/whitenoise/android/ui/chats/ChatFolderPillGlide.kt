package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

private val GLIDE_CHIP_HEIGHT = 32.dp
private val GLIDE_AMOLED_STROKE = 1.dp
private const val GLIDE_LIGHT_FILL_ALPHA = 0.16f
private const val GLIDE_MIN_TRAVEL_PX = 2f
internal val CHAT_FOLDER_SWIPE_EDGE_EXCLUSION = 28.dp
internal val CHAT_FOLDER_SWIPE_BOUNDARY_MAX = 48.dp
internal val CHAT_FOLDER_SWIPE_FLING_VELOCITY = 420.dp
internal const val CHAT_FOLDER_SWIPE_AXIS_RATIO = 1.35f
internal const val CHAT_FOLDER_SWIPE_COMMIT_FRACTION = 0.20f
internal const val CHAT_FOLDER_SWIPE_RETURN_MILLIS = 180
internal const val CHAT_FOLDER_MAX_SEED_PROGRESS = 0.92f
private const val CHAT_FOLDER_COMMIT_HOLD_TIMEOUT_MILLIS = 150L
private const val CHAT_FOLDER_SWIPE_BOUNDARY_DAMPING = 0.22f
private const val CHAT_FOLDER_ROOT_PILL_KEY = "scope:all"

/** One navigable folder slot ordered to match [ChatFolderPills]. */
internal data class ChatFolderSwipeSlot(
    val folderId: String?,
    val pillKey: String,
    val transitionKey: String?,
)

/** Builds the ordered folder sequence matching [ChatFolderPills] for interactive horizontal swipes. */
internal fun chatFolderSequence(chips: List<ChatFolderChipModel>): List<ChatFolderSwipeSlot> {
    val showRoot = chips.none { it.unfilteredHome }
    return buildList(chips.size + if (showRoot) 1 else 0) {
        if (showRoot) add(ChatFolderSwipeSlot(null, CHAT_FOLDER_ROOT_PILL_KEY, null))
        for (chip in chips) {
            add(ChatFolderSwipeSlot(chip.folderId, chip.folderId, chip.folderId))
        }
    }
}

/** Resolves the neighbor folder reached by dragging horizontally by [dragDx] in [layoutDirection]. */
internal fun chatFolderSwipeNeighbor(
    sequence: List<ChatFolderSwipeSlot>,
    currentIndex: Int,
    dragDx: Float,
    layoutDirection: LayoutDirection,
): ChatFolderSwipeSlot? {
    if (dragDx == 0f || currentIndex !in sequence.indices) return null
    val physicalSign = if (dragDx < 0f) 1 else -1
    val logicalDelta = if (layoutDirection == LayoutDirection.Rtl) -physicalSign else physicalSign
    return sequence.getOrNull(currentIndex + logicalDelta)
}

/** Damps drag beyond the first or last folder so boundaries give gentle tactile resistance. */
internal fun chatFolderRubberBandOffset(
    rawDx: Float,
    maxOffsetPx: Float,
): Float = (rawDx * CHAT_FOLDER_SWIPE_BOUNDARY_DAMPING).coerceIn(-maxOffsetPx, maxOffsetPx)

/** Interpolates the gliding selection capsule bounds between [from] and [to] at [progress]. */
internal fun chatFolderPillGlideRect(
    from: Rect,
    to: Rect,
    progress: Float,
): Rect {
    val p = progress.coerceIn(0f, 1f)
    return Rect(
        left = from.left + (to.left - from.left) * p,
        top = from.top + (to.top - from.top) * p,
        right = from.right + (to.right - from.right) * p,
        bottom = from.bottom + (to.bottom - from.bottom) * p,
    )
}

/** Tracks live pill rects inside [ChatFolderPills] and animates a transient gliding selection capsule. */
@Stable
internal class ChatFolderPillGlideState(
    initialKey: String,
    internal var swipeState: ChatFolderSwipeState? = null,
) {
    private val itemBounds = HashMap<String, Rect>()
    internal var hostCoordinates: LayoutCoordinates? = null
    internal var selectedKey: String = initialKey
    internal var previousSelectedKey: String? = null
    internal var fromRect: Rect? = null
    internal var targetKey: String? = null
    internal var pendingGlide: Boolean = false
    internal var pendingDurationMillis: Int = CHAT_FOLDER_TRANSITION_MILLIS
    internal var pendingPreserveVelocity: Boolean = false
    internal var isGliding by mutableStateOf(false)
    internal val progress = Animatable(1f)

    /** True while an animated glide or a 1:1 swipe with measured endpoints owns the AMOLED outline. */
    internal val ownsAmoledBorder: Boolean
        get() = isGliding || hasScrubRects()

    private fun hasScrubRects(): Boolean {
        val swipe = swipeState ?: return false
        return swipe.isScrubbing &&
            swipe.scrubFromPillKey?.let(itemBounds::containsKey) == true &&
            swipe.scrubTargetPillKey?.let(itemBounds::containsKey) == true
    }

    /** Records a visible folder pill's bounds in the [ChatFolderPills] strip's coordinate space. */
    internal fun recordPill(
        key: String,
        coordinates: LayoutCoordinates,
    ) {
        val host = hostCoordinates?.takeIf { it.isAttached }
        val topLeft =
            if (host != null && coordinates.isAttached) {
                host.localPositionOf(coordinates, Offset.Zero)
            } else {
                coordinates.positionInParent()
            }
        itemBounds[key] =
            Rect(
                offset = topLeft,
                size = Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()),
            )
    }

    /** Captures the live capsule rect when [nextKey] replaces [selectedKey] so Frame 0 starts without jumping. */
    internal fun onSelectionChanged(
        nextKey: String,
        animationsEnabled: Boolean,
    ) {
        if (nextKey == selectedKey) return
        if (!animationsEnabled) {
            previousSelectedKey = selectedKey
            selectedKey = nextKey
            clear()
            return
        }
        val swipeSeed = swipeState?.consumePillSeed()
        val isMidFlightReversal = isGliding && progress.value < 1f && nextKey == previousSelectedKey
        val bodyProgress = swipeState?.bodyProgressProvider?.invoke()
        val reversalRemaining = bodyProgress?.takeIf { it < 1f } ?: currentProgress()
        val origin = swipeSeed?.first ?: currentRenderedRect() ?: itemBounds[selectedKey]
        val target = itemBounds[nextKey]
        previousSelectedKey = selectedKey
        selectedKey = nextKey
        if (hasGlideTravel(origin, target)) {
            fromRect = origin
            targetKey = nextKey
            pendingGlide = true
            pendingPreserveVelocity = swipeSeed != null || isMidFlightReversal
            pendingDurationMillis =
                resolvePendingDuration(swipeSeed?.second, isMidFlightReversal, reversalRemaining)
            isGliding = true
        } else {
            clear()
        }
    }

    private fun hasGlideTravel(
        origin: Rect?,
        target: Rect?,
    ): Boolean =
        origin != null &&
            target != null &&
            (
                abs(target.left - origin.left) > GLIDE_MIN_TRAVEL_PX ||
                    abs(target.width - origin.width) > GLIDE_MIN_TRAVEL_PX
            )

    private fun resolvePendingDuration(
        swipeSeedProgress: Float?,
        isMidFlightReversal: Boolean,
        liveProgress: Float,
    ): Int =
        when {
            swipeSeedProgress != null ->
                (CHAT_FOLDER_TRANSITION_MILLIS * (1f - swipeSeedProgress)).roundToInt().coerceAtLeast(1)
            isMidFlightReversal ->
                (CHAT_FOLDER_TRANSITION_MILLIS * liveProgress).roundToInt().coerceAtLeast(1)
            else -> CHAT_FOLDER_TRANSITION_MILLIS
        }

    /** Returns the active gliding or finger-scrubbed capsule rect, or null at rest so settled pixels stay exact. */
    internal fun currentRenderedRect(): Rect? {
        val swipe = swipeState
        if (swipe != null && swipe.isScrubbing) {
            val from = swipe.scrubFromPillKey?.let(itemBounds::get)
            val to = swipe.scrubTargetPillKey?.let(itemBounds::get)
            if (from != null && to != null) {
                return chatFolderPillGlideRect(from, to, swipe.scrubFraction)
            }
        }
        val start = fromRect
        val target = targetKey?.let(itemBounds::get)
        val p = (if (pendingGlide) 0f else progress.value).coerceIn(0f, 1f)
        val active =
            isGliding &&
                start != null &&
                target != null &&
                (
                    abs(target.left - start.left) > GLIDE_MIN_TRAVEL_PX ||
                        abs(target.width - start.width) > GLIDE_MIN_TRAVEL_PX
                )
        return if (active) chatFolderPillGlideRect(requireNotNull(start), requireNotNull(target), p) else null
    }

    /** Returns live progress (`0f..1f`) for the active glide or finger scrub. */
    internal fun currentProgress(): Float {
        val swipe = swipeState
        if (swipe != null && swipe.isScrubbing) return swipe.scrubFraction.coerceIn(0f, 1f)
        return (if (pendingGlide) 0f else progress.value).coerceIn(0f, 1f)
    }

    /** Clears transient glide geometry once settled or when animations are disabled. */
    internal fun clear() {
        fromRect = null
        targetKey = null
        pendingGlide = false
        pendingDurationMillis = CHAT_FOLDER_TRANSITION_MILLIS
        pendingPreserveVelocity = false
        isGliding = false
    }
}

/** Remembers and drives the [ChatFolderPillGlideState] synchronized with [CHAT_FOLDER_TRANSITION_MILLIS]. */
@Composable
internal fun rememberChatFolderPillGlide(
    selectedKey: String,
    animationsEnabled: Boolean,
    swipeState: ChatFolderSwipeState? = null,
): ChatFolderPillGlideState {
    val state = remember { ChatFolderPillGlideState(selectedKey, swipeState) }
    state.swipeState = swipeState
    swipeState?.livePillRectProvider = state::currentRenderedRect
    state.onSelectionChanged(selectedKey, animationsEnabled)
    LaunchedEffect(selectedKey, animationsEnabled) {
        if (!animationsEnabled) {
            state.clear()
            state.progress.snapTo(1f)
            return@LaunchedEffect
        }
        if (!state.pendingGlide) return@LaunchedEffect
        state.pendingGlide = false
        val duration = state.pendingDurationMillis
        val easing = if (state.pendingPreserveVelocity) ChatFolderSwipeSettleEasing else ChatFolderTransitionEasing
        state.progress.snapTo(0f)
        try {
            state.progress.animateTo(1f, tween(duration, easing = easing))
        } finally {
            if (!state.pendingGlide) state.clear()
        }
    }
    return state
}

/** Tracks one folder pill's bounds inside its strip so the selection capsule can glide from/to it. */
internal fun Modifier.trackChatFolderPill(
    glide: ChatFolderPillGlideState,
    key: String,
): Modifier = onGloballyPositioned { glide.recordPill(key, it) }

/** Placement animation spec for folder pills when the selected checkmark widens or narrows a chip. */
@Composable
internal fun rememberChatFolderPillPlacementSpec(animationsEnabled: Boolean): FiniteAnimationSpec<IntOffset>? =
    remember(animationsEnabled) {
        if (animationsEnabled) {
            tween(CHAT_FOLDER_TRANSITION_MILLIS, easing = ChatFolderTransitionEasing)
        } else {
            null
        }
    }

/** Returns a modifier drawing a transient gliding selection capsule across [ChatFolderPills] during switches. */
@Composable
internal fun rememberChatFolderPillGlideModifier(glide: ChatFolderPillGlideState): Modifier {
    val amoled = isAmoledSurfaceTheme()
    val amoledOutlineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
    val tonalContainerColor = MaterialTheme.colorScheme.secondaryContainer
    return Modifier.chatFolderPillGlide(glide, amoled, amoledOutlineColor, tonalContainerColor)
}

/** Draws a transient gliding selection capsule using explicit theme colors. */
internal fun Modifier.chatFolderPillGlide(
    glide: ChatFolderPillGlideState,
    amoled: Boolean,
    amoledOutlineColor: Color,
    tonalContainerColor: Color,
): Modifier =
    onGloballyPositioned { glide.hostCoordinates = it }.drawWithContent {
        drawContent()
        val rect = glide.currentRenderedRect() ?: return@drawWithContent
        val p = glide.currentProgress()
        val chipHeight = minOf(rect.height, GLIDE_CHIP_HEIGHT.toPx())
        val top = rect.center.y - chipHeight / 2f
        val radius = CornerRadius(chipHeight / 2f, chipHeight / 2f)
        if (amoled) {
            val stroke = GLIDE_AMOLED_STROKE.toPx()
            drawRoundRect(
                color = amoledOutlineColor,
                topLeft = Offset(rect.left + stroke / 2f, top + stroke / 2f),
                size = Size((rect.width - stroke).coerceAtLeast(0f), (chipHeight - stroke).coerceAtLeast(0f)),
                cornerRadius = radius,
                style = Stroke(width = stroke),
            )
        } else {
            val bellEnvelope = sin(PI * p.toDouble()).toFloat().coerceIn(0f, 1f)
            drawRoundRect(
                color = tonalContainerColor.copy(alpha = GLIDE_LIGHT_FILL_ALPHA * bellEnvelope),
                topLeft = Offset(rect.left, top),
                size = Size(rect.width, chipHeight),
                cornerRadius = radius,
            )
        }
    }

/** True while the folder-manager sheet can open for the same unlocked account and runtime. */
internal fun canOpenChatFolderManager(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
): Boolean =
    appState.activeAccountRef == accountRef &&
        appState.runtimeGeneration == runtimeGeneration &&
        !appState.signOutInProgress &&
        !appState.wipeInProgress

/**
 * Shared draw-phase state coupling an interactive horizontal chat-list drag to the folder pill strip
 * and seeding [ChatFolderTransitionState] on release for a zero-jump handoff.
 */
@Stable
internal class ChatFolderSwipeState {
    internal var dragOffsetPx by mutableFloatStateOf(0f)
    internal var scrubFromPillKey: String? = null
    internal var scrubTargetPillKey: String? = null
    internal var scrubFraction by mutableFloatStateOf(0f)
    internal var isScrubbing by mutableStateOf(false)
    internal var committedSeedFolderKey: String? = null
    internal var committedSeedProgress: Float = 0f
    internal var committedSeedPillRect: Rect? = null
    internal var committedSeedPillProgress: Float = 0f
    internal var livePillRectProvider: (() -> Rect?)? = null
    internal var bodyProgressProvider: (() -> Float)? = null
    internal var avatarSelect: ((String?) -> Unit)? = null
    internal var hostSwipeEnabled: Boolean = false
    internal var hostOnSelect: ((String?) -> Unit)? = null
    private var returnJob: Job? = null
    private var commitHoldJob: Job? = null

    internal fun bind(
        listIdle: Boolean,
        actionSheetChatId: String?,
        actionMenuOwner: ChatContextMenuOwner,
        onSelectFolder: (String?) -> Unit,
    ) {
        hostSwipeEnabled = listIdle && actionSheetChatId == null && !actionMenuOwner.pointerHeld
        hostOnSelect = onSelectFolder
    }

    internal fun cancelReturn() {
        returnJob?.cancel()
        returnJob = null
    }

    private fun cancelCommitHold() {
        commitHoldJob?.cancel()
        commitHoldJob = null
    }

    internal fun updateDrag(
        offsetPx: Float,
        fromPillKey: String?,
        targetPillKey: String?,
        fraction: Float,
    ) {
        cancelReturn()
        cancelCommitHold()
        dragOffsetPx = offsetPx
        scrubFromPillKey = fromPillKey
        scrubTargetPillKey = targetPillKey
        scrubFraction = fraction.coerceIn(0f, 1f)
        isScrubbing = fromPillKey != null && targetPillKey != null && scrubFraction > 0f
    }

    /** Seeds the folder switch while holding live drag/scrub state across async selection handoff. */
    internal fun commitTo(
        targetTransitionKey: String?,
        fraction: Float,
        scope: CoroutineScope? = null,
    ) {
        cancelReturn()
        cancelCommitHold()
        val seed = fraction.coerceIn(0f, CHAT_FOLDER_MAX_SEED_PROGRESS)
        committedSeedFolderKey = targetTransitionKey
        committedSeedProgress = seed
        committedSeedPillRect = livePillRectProvider?.invoke()
        committedSeedPillProgress = seed
        if (scope != null) {
            var holdJob: Job? = null
            holdJob =
                scope.launch(start = CoroutineStart.LAZY) {
                    delay(CHAT_FOLDER_COMMIT_HOLD_TIMEOUT_MILLIS)
                    if (commitHoldJob === holdJob) {
                        clearScrub()
                        committedSeedFolderKey = null
                        committedSeedProgress = 0f
                        committedSeedPillRect = null
                        committedSeedPillProgress = 0f
                    }
                }
            commitHoldJob = holdJob
            holdJob.start()
        } else {
            clearScrub()
        }
    }

    internal fun animateBack(scope: CoroutineScope) {
        cancelReturn()
        cancelCommitHold()
        val startOffset = dragOffsetPx
        val startFraction = scrubFraction
        if (startOffset == 0f && startFraction == 0f) {
            clearScrub()
            return
        }
        var ownJob: Job? = null
        ownJob =
            scope.launch(start = CoroutineStart.LAZY) {
                val anim = Animatable(1f)
                try {
                    anim.animateTo(0f, tween(CHAT_FOLDER_SWIPE_RETURN_MILLIS, easing = ChatFolderTransitionEasing)) {
                        dragOffsetPx = startOffset * value
                        scrubFraction = startFraction * value
                    }
                } finally {
                    if (returnJob === ownJob) {
                        returnJob = null
                        clearScrub()
                    }
                }
            }
        returnJob = ownJob
        ownJob.start()
    }

    internal fun consumeTransitionSeed(folderKey: String?): Float? {
        if (committedSeedFolderKey != folderKey) return null
        cancelCommitHold()
        val seed = committedSeedProgress
        committedSeedFolderKey = null
        committedSeedProgress = 0f
        dragOffsetPx = 0f
        return seed
    }

    internal fun consumePillSeed(): Pair<Rect, Float>? {
        val rect = committedSeedPillRect ?: return null
        val progress = committedSeedPillProgress
        committedSeedPillRect = null
        committedSeedPillProgress = 0f
        scrubFromPillKey = null
        scrubTargetPillKey = null
        scrubFraction = 0f
        isScrubbing = false
        return rect to progress
    }

    internal fun clearScrub() {
        dragOffsetPx = 0f
        scrubFromPillKey = null
        scrubTargetPillKey = null
        scrubFraction = 0f
        isScrubbing = false
    }

    internal fun clearAll() {
        cancelReturn()
        cancelCommitHold()
        clearScrub()
        committedSeedFolderKey = null
        committedSeedProgress = 0f
        committedSeedPillRect = null
        committedSeedPillProgress = 0f
    }
}
