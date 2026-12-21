package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlin.math.abs

internal const val CHAT_FOLDER_TRANSITION_MILLIS = APP_MOTION_OPEN_MILLIS
internal val ChatFolderTransitionEasing: Easing = FastOutSlowInEasing
private val CHAT_FOLDER_FALLBACK_SLIDE = 36.dp
private val CHAT_FOLDER_PAGE_GUTTER = 16.dp
private const val FAST_OUT_SLOW_IN_X1 = 0.4f
private const val FAST_OUT_SLOW_IN_X2 = 0.2f
private const val MILLIS_PER_SECOND = 1000f

/**
 * [ChatFolderTransitionEasing] with its start tilted to [initialSlope], the starting speed as a multiple of the
 * average speed. A retarget that keeps moving the same way therefore continues at its current speed instead of
 * restarting from rest. Slopes above 2.5 are capped so the curve never overshoots.
 */
internal fun chatFolderRetargetEasing(initialSlope: Float): Easing =
    if (initialSlope <= 0f) {
        ChatFolderTransitionEasing
    } else {
        val startY = (FAST_OUT_SLOW_IN_X1 * initialSlope).coerceAtMost(1f)
        CubicBezierEasing(FAST_OUT_SLOW_IN_X1, startY, FAST_OUT_SLOW_IN_X2, 1f)
    }

/** Starting slope for [chatFolderRetargetEasing] when [velocity] units per second must cover [distance] units. */
internal fun chatFolderRetargetSlope(
    velocity: Float,
    distance: Float,
): Float = if (distance == 0f) 0f else velocity * CHAT_FOLDER_TRANSITION_MILLIS / MILLIS_PER_SECOND / distance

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

/**
 * Normalizes an explicit unfiltered home folder ID onto `null`, the unselected key. Chips that load
 * later for an unchanged selection therefore never start a switch or block a tap.
 */
internal fun chatFolderTransitionKey(
    chips: List<ChatFolderChipModel>,
    selectedFolderId: String?,
): String? = selectedFolderId?.takeUnless { id -> chips.any { it.unfilteredHome && it.folderId == id } }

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
    travelPages: Int = 1,
): ChatFolderSlideOffsets {
    val p = progress.coerceIn(0f, 1f)
    val span =
        if (hasDepartingSnapshot) {
            widthPx + gutterPx.coerceAtLeast(0f)
        } else {
            minOf(widthPx, fallbackSlidePx)
        }
    val sign = if (physicalDirection >= 0) 1f else -1f
    val incomingX = span * sign * (1f - p) * travelPages
    val outgoingX = if (hasDepartingSnapshot) incomingX - span * sign else 0f
    return ChatFolderSlideOffsets(outgoingX = outgoingX, incomingX = incomingX)
}

/**
 * Holds the GPU-layer transition state for switching between chat folders within one unlocked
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

    private data class Page(
        val slot: Int,
        val key: String?,
    )

    private data class VisiblePage(
        val page: Page,
        val offset: Float,
    )

    // The target comes first. Each older page is one width plus the gutter farther behind it.
    private var pages = listOf(Page(0, initialFolderKey))
    internal val activeSlot get() = pages.first().slot
    internal val departingSlot get() = pages.getOrNull(1)?.slot
    internal val departingFolderKey get() = pages.getOrNull(1)?.key
    internal val trailingSlot get() = pages.getOrNull(2)?.slot
    internal val travelPages get() = pages.lastIndex.coerceAtLeast(1)
    internal var switching by mutableStateOf(false)
        private set
    internal var hasRecordedActive: Boolean = false

    /** False until this owner's list first draws. Before that no folder is on screen to slide away from. */
    internal var ownerDrawn: Boolean = false
    internal var logicalDirection: Int = 1
    internal var pendingStartProgress: Float? = null

    /** Speed carried into the next run, as progress per second of the new travel. */
    internal var pendingStartVelocity: Float = 0f
    internal var drawEnabled by mutableStateOf(true)
    internal var transitionGeneration by mutableIntStateOf(0)
    internal val progress = Animatable(1f)

    /**
     * Synchronously updates layer slots on folder change before Frame 0 draws, avoiding a 1-frame flash. A change
     * before the owner's first draw, such as a new account's folder reset, settles at once and keeps input open.
     */
    internal fun syncFolder(
        folderKey: String?,
        folderIndex: Int,
        animationsEnabled: Boolean,
        allowed: Boolean,
    ) {
        if (!animationsEnabled || !allowed || !ownerDrawn) {
            clear(folderKey, folderIndex)
            return
        }
        if (folderKey == committedFolderKey) {
            committedIndex = folderIndex
            return
        }
        hasRecordedActive = retarget(folderKey, folderIndex)
        committedFolderKey = folderKey
        committedIndex = folderIndex
        switching = true
        transitionGeneration += 1
    }

    /**
     * At most two pages intersect the viewport. Keep both at their current offsets, even if a
     * third folder is selected. Reuse an on-screen target or place a new one just beyond the
     * leading page. Offscreen slots are immediately recyclable, including on repeated taps.
     * Returns true when the target is a page already drawn on screen, so its layer stays valid.
     */
    private fun retarget(
        folderKey: String?,
        folderIndex: Int,
    ): Boolean {
        // Preserve the last visible velocity even if another tap arrived before the retarget was drawn.
        val pageVelocity = (if (pendingStartProgress == null) progress.velocity else pendingStartVelocity) * travelPages
        val previousDirection = logicalDirection
        val distance = (1f - currentProgress()) * pages.lastIndex
        val visible =
            pages.mapIndexedNotNull { index, page ->
                val x = (distance - index) * logicalDirection
                if ((index != 0 || hasRecordedActive) && abs(x) < 1f) VisiblePage(page, x) else null
            }
        val returning = visible.firstOrNull { it.page.key == folderKey }
        val advancing = returning?.let { it.offset >= 0f } ?: (folderIndex >= committedIndex)
        logicalDirection = if (advancing) 1 else -1
        val departing = visible.filterNot { it == returning }.sortedByDescending { it.offset * logicalDirection }
        val target = returning?.page ?: Page((0..2).first { slot -> visible.none { it.page.slot == slot } }, folderKey)
        val leadingOffset = departing.firstOrNull()?.offset ?: 0f
        val remaining = returning?.let { abs(it.offset) } ?: (1f + leadingOffset * logicalDirection)
        pages = listOf(target) + departing.map { it.page }
        pendingStartProgress = (1f - remaining / travelPages).coerceIn(0f, 1f)
        pendingStartVelocity = (pageVelocity * previousDirection * logicalDirection / travelPages).coerceAtLeast(0f)
        return returning != null
    }

    /** Returns the live transition progress (`0f..1f`), including synchronous Frame 0 before effects run. */
    internal fun currentProgress(): Float = (pendingStartProgress ?: progress.value).coerceIn(0f, 1f)

    /** Clears all departing visual state so no previous folder survives past settle or security boundaries. */
    internal fun clear(
        folderKey: String? = committedFolderKey,
        folderIndex: Int = committedIndex,
    ) {
        committedFolderKey = folderKey
        committedIndex = folderIndex
        hasRecordedActive = false
        finishTransition()
    }

    /** Marks an in-flight switch complete and drops the departing snapshot reference. */
    internal fun finishTransition() {
        pages = listOf(Page(activeSlot, committedFolderKey))
        pendingStartProgress = null
        pendingStartVelocity = 0f
        switching = false
    }
}

/** Convenience overload deriving the unlocked account owner boundary from [appState]. */
@Composable
internal fun rememberChatFolderTransitionState(
    appState: WhiteNoiseAppState,
    folderId: String?,
    chips: List<ChatFolderChipModel>,
): ChatFolderTransitionState =
    rememberChatFolderTransitionState(
        owner = appState.activeAccountRef to appState.runtimeGeneration,
        folderId = folderId,
        chips = chips,
        allowed =
            appState.activeAccountRef != null &&
                !appState.appLock.screenVisible &&
                !appState.signOutInProgress &&
                !appState.wipeInProgress,
    )

/**
 * Syncs and drives the folder switch for [owner]. Call it before anything that reads
 * [ChatFolderTransitionState.switching] in the same pass, so the first frame of a switch already sees it.
 */
@Composable
internal fun rememberChatFolderTransitionState(
    owner: Any,
    folderId: String?,
    chips: List<ChatFolderChipModel>,
    allowed: Boolean = true,
): ChatFolderTransitionState {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val folderKey = chatFolderTransitionKey(chips, folderId)
    val folderIndex = chatFolderSelectedIndex(chips, folderId)
    val state = remember(owner) { ChatFolderTransitionState(folderKey, folderIndex) }
    val destinationCount = chips.size + if (chips.none { it.unfilteredHome }) 1 else 0
    state.syncFolder(folderKey, folderIndex, animationsEnabled, allowed)
    state.drawEnabled = animationsEnabled && allowed && (destinationCount > 1 || state.switching)

    val generation = state.transitionGeneration
    LaunchedEffect(state, generation, animationsEnabled, allowed) {
        if (!animationsEnabled || !allowed) {
            state.clear(folderKey, folderIndex)
            state.progress.snapTo(1f)
            return@LaunchedEffect
        }
        val start = state.pendingStartProgress ?: return@LaunchedEffect
        val slope = chatFolderRetargetSlope(state.pendingStartVelocity, 1f - start)
        state.progress.snapTo(start)
        state.pendingStartProgress = null
        // One fixed duration keeps the list landing with the pill ring, which glides for the same time.
        try {
            state.progress.animateTo(1f, tween(CHAT_FOLDER_TRANSITION_MILLIS, easing = chatFolderRetargetEasing(slope)))
        } finally {
            if (state.transitionGeneration == generation) state.finishTransition()
        }
    }
    return state
}

/**
 * Returns a draw-phase modifier that animates switching between chat folders (populated or empty)
 * with a directional edge-to-edge horizontal slide synchronized with the folder pill strip.
 * Old folders leave composition immediately; only an inert GPU layer glides out within the same
 * unlocked account owner.
 */
@Composable
internal fun rememberChatFolderTransition(
    owner: Any,
    folderId: String?,
    chips: List<ChatFolderChipModel>,
    allowed: Boolean = true,
): Modifier = rememberChatFolderTransitionModifier(rememberChatFolderTransitionState(owner, folderId, chips, allowed))

/** Draw and input modifier for [state]; see [rememberChatFolderTransition]. */
@Composable
internal fun rememberChatFolderTransitionModifier(state: ChatFolderTransitionState): Modifier {
    val layoutDirection = LocalLayoutDirection.current
    val fallbackSlidePx = with(LocalDensity.current) { CHAT_FOLDER_FALLBACK_SLIDE.toPx() }
    val pageGutterPx = with(LocalDensity.current) { CHAT_FOLDER_PAGE_GUTTER.toPx() }
    val layers =
        key(state) {
            val first = rememberGraphicsLayer()
            val second = rememberGraphicsLayer()
            val third = rememberGraphicsLayer()
            remember { listOf(first, second, third) }
        }
    // Keep the new folder's semantics current, but do not hit-test rows at their future positions.
    return Modifier
        .cancelPointersAcrossChatListMotion(!state.switching)
        .chatFolderTransitionDraw(
            state = state,
            layers = layers,
            enabled = state.drawEnabled,
            layoutDirection = layoutDirection,
            fallbackSlidePx = fallbackSlidePx,
            pageGutterPx = pageGutterPx,
        )
}

/** Records the live folder into its active GPU layer and composites the departing/entering horizontal slide. */
@Suppress("LongParameterList")
private fun Modifier.chatFolderTransitionDraw(
    state: ChatFolderTransitionState,
    layers: List<GraphicsLayer>,
    enabled: Boolean,
    layoutDirection: LayoutDirection,
    fallbackSlidePx: Float,
    pageGutterPx: Float,
): Modifier =
    clipToBounds().drawWithContent {
        state.ownerDrawn = true
        if (!enabled) {
            drawContent()
            return@drawWithContent
        }
        val activeLayer = layers[state.activeSlot]
        val departingLayer = state.departingSlot?.let(layers::get)
        val p = state.currentProgress()
        // Render each folder once during travel. Late query results become visible when the page settles.
        if (!state.hasRecordedActive || p >= 1f) {
            activeLayer.record { this@drawWithContent.drawContent() }
            state.hasRecordedActive = true
        }
        if (p >= 1f) {
            drawLayer(activeLayer)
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
                travelPages = state.travelPages,
            )
        state.trailingSlot?.let { slot ->
            val x = offsets.outgoingX - physicalDirection * (size.width + pageGutterPx)
            translate(left = x) { drawLayer(layers[slot]) }
        }
        if (departingLayer != null) {
            translate(left = offsets.outgoingX) { drawLayer(departingLayer) }
        }
        translate(left = offsets.incomingX) { drawLayer(activeLayer) }
    }
