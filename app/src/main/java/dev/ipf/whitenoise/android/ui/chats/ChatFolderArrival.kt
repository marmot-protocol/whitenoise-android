package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlin.math.roundToInt

internal const val CHAT_FOLDER_TRANSITION_MILLIS = 240
private val CHAT_FOLDER_FALLBACK_SLIDE = 36.dp
private val CHAT_FOLDER_EDGE_SHADOW_WIDTH = 14.dp
private const val CHAT_FOLDER_EDGE_SHADOW_ALPHA = 0.14f
private const val CHAT_FOLDER_SHADOW_ALPHA_EPSILON = 0.002f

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
internal fun chatFolderSlideOffsets(
    progress: Float,
    widthPx: Float,
    physicalDirection: Int,
    hasDepartingSnapshot: Boolean,
    fallbackSlidePx: Float = widthPx,
): ChatFolderSlideOffsets {
    val p = progress.coerceIn(0f, 1f)
    val span = if (hasDepartingSnapshot) widthPx else minOf(widthPx, fallbackSlidePx)
    val sign = if (physicalDirection >= 0) 1f else -1f
    val incomingX = span * sign * (1f - p)
    val outgoingX = if (hasDepartingSnapshot) -widthPx * sign * p else 0f
    return ChatFolderSlideOffsets(outgoingX = outgoingX, incomingX = incomingX)
}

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
    internal var transitionGeneration by mutableIntStateOf(0)
    internal val progress = Animatable(1f)

    /** Synchronously updates layer slots on folder change before Frame 0 draws, avoiding a 1-frame flash. */
    internal fun syncFolder(
        folderKey: String?,
        folderIndex: Int,
        animationsEnabled: Boolean,
        allowed: Boolean,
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
            pendingStartProgress = 0f
        }
        hasRecordedActive = false
        committedFolderKey = folderKey
        committedIndex = folderIndex
        pendingSwitch = true
        transitionGeneration += 1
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
internal fun rememberChatFolderTransition(
    appState: WhiteNoiseAppState,
    folderId: String?,
    chips: List<ChatFolderChipModel>,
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
    )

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
): Modifier {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val layoutDirection = LocalLayoutDirection.current
    val fallbackSlidePx = with(LocalDensity.current) { CHAT_FOLDER_FALLBACK_SLIDE.toPx() }
    val edgeShadowPx = with(LocalDensity.current) { CHAT_FOLDER_EDGE_SHADOW_WIDTH.toPx() }
    val folderKey = chatFolderTransitionKey(chips, folderId)
    val folderIndex = chatFolderSelectedIndex(chips, folderId)
    val state = remember(owner) { ChatFolderTransitionState(folderKey, folderIndex) }
    val layer0 = key(owner) { rememberGraphicsLayer() }
    val layer1 = key(owner) { rememberGraphicsLayer() }
    state.syncFolder(folderKey, folderIndex, animationsEnabled, allowed)

    LaunchedEffect(owner, state.transitionGeneration, animationsEnabled, allowed) {
        if (!animationsEnabled || !allowed) {
            state.clear(folderKey, folderIndex)
            state.progress.snapTo(1f)
            return@LaunchedEffect
        }
        val start = state.pendingStartProgress ?: return@LaunchedEffect
        state.pendingSwitch = false
        state.pendingStartProgress = null
        state.progress.snapTo(start)
        val remaining = (1f - start).coerceIn(0f, 1f)
        val duration = (CHAT_FOLDER_TRANSITION_MILLIS * remaining).roundToInt().coerceAtLeast(1)
        try {
            state.progress.animateTo(1f, tween(duration, easing = AppMotionOpenEasing))
        } finally {
            if (!state.pendingSwitch) state.finishTransition()
        }
    }

    return Modifier.chatFolderTransitionDraw(
        state = state,
        layer0 = layer0,
        layer1 = layer1,
        enabled = animationsEnabled && allowed,
        layoutDirection = layoutDirection,
        fallbackSlidePx = fallbackSlidePx,
        edgeShadowPx = edgeShadowPx,
    )
}

/** Records the live folder into its active GPU layer and composites the departing/entering horizontal slide. */
@Suppress("LongParameterList")
private fun Modifier.chatFolderTransitionDraw(
    state: ChatFolderTransitionState,
    layer0: GraphicsLayer,
    layer1: GraphicsLayer,
    enabled: Boolean,
    layoutDirection: LayoutDirection,
    fallbackSlidePx: Float,
    edgeShadowPx: Float,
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
            )
        if (departingLayer != null) {
            translate(left = offsets.outgoingX) { drawLayer(departingLayer) }
        }
        translate(left = offsets.incomingX) {
            drawLayer(activeLayer)
            drawIncomingLeadingEdgeShadow(
                physicalDirection = physicalDirection,
                shadowWidthPx = edgeShadowPx,
                progress = p,
            )
        }
    }

/** Draws a soft directional shadow along the incoming folder's leading edge while the slide is in flight. */
private fun DrawScope.drawIncomingLeadingEdgeShadow(
    physicalDirection: Int,
    shadowWidthPx: Float,
    progress: Float,
) {
    val alpha = CHAT_FOLDER_EDGE_SHADOW_ALPHA * (1f - progress).coerceIn(0f, 1f)
    if (alpha <= CHAT_FOLDER_SHADOW_ALPHA_EPSILON || shadowWidthPx <= 0f) return
    val shadowColor = Color.Black.copy(alpha = alpha)
    if (physicalDirection >= 0) {
        val brush =
            Brush.horizontalGradient(listOf(Color.Transparent, shadowColor), startX = -shadowWidthPx, endX = 0f)
        drawRect(
            brush = brush,
            topLeft = Offset(-shadowWidthPx, 0f),
            size = Size(shadowWidthPx, size.height),
        )
    } else {
        drawRect(
            brush =
                Brush.horizontalGradient(
                    listOf(shadowColor, Color.Transparent),
                    startX = size.width,
                    endX = size.width + shadowWidthPx,
                ),
            topLeft = Offset(size.width, 0f),
            size = Size(shadowWidthPx, size.height),
        )
    }
}
