package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

private val GLIDE_CHIP_HEIGHT = 32.dp
private val GLIDE_AMOLED_STROKE = 1.dp
private const val GLIDE_LIGHT_FILL_ALPHA = 0.16f
private const val GLIDE_MIN_TRAVEL_PX = 2f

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
) {
    private val itemBounds = HashMap<String, Rect>()
    internal var hostCoordinates: LayoutCoordinates? = null
    internal var selectedKey: String = initialKey
    internal var fromRect: Rect? = null
    internal var targetKey: String? = null
    internal var pendingGlide: Boolean = false

    /** Starting slope for the next glide's easing, so a retarget keeps the capsule's current speed. */
    internal var pendingSlope: Float = 0f

    /** Fill strength when a glide was retargeted; the new glide fades out from here instead of from zero. */
    internal var envelopeFrom: Float = 0f
    internal var isGliding by mutableStateOf(false)
    internal var glideGeneration by mutableIntStateOf(0)
    internal val progress = Animatable(1f)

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
            selectedKey = nextKey
            clear()
            return
        }
        val rendered = currentRenderedRect()
        val origin = rendered ?: itemBounds[selectedKey]
        val target = itemBounds[nextKey]
        val leftVelocity = glideLeftVelocity()
        envelopeFrom = if (rendered != null) glideEnvelope(currentProgress()) else 0f
        selectedKey = nextKey
        val canGlide =
            origin != null &&
                target != null &&
                (
                    abs(target.left - origin.left) > GLIDE_MIN_TRAVEL_PX ||
                        abs(target.width - origin.width) > GLIDE_MIN_TRAVEL_PX
                )
        if (canGlide) {
            fromRect = origin
            targetKey = nextKey
            pendingSlope = chatFolderRetargetSlope(leftVelocity, target.left - origin.left).coerceAtLeast(0f)
            pendingGlide = true
            isGliding = true
            glideGeneration += 1
        } else {
            clear()
        }
    }

    /** Returns the active gliding capsule rect while [isGliding], or null at rest so settled pixels stay exact. */
    internal fun currentRenderedRect(): Rect? {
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

    /** Keeps the carried speed until the new tween has produced a nonzero sample. */
    private fun glideLeftVelocity(): Float {
        val start = fromRect
        val target = targetKey?.let(itemBounds::get)
        if (!isGliding || start == null || target == null) return 0f
        val progressPerSecond =
            if (currentProgress() == 0f) pendingSlope * 1000f / CHAT_FOLDER_TRANSITION_MILLIS else progress.velocity
        return progressPerSecond * (target.left - start.left)
    }

    /** Light-theme fill strength: a bell over a fresh glide, or a fade from [envelopeFrom] after a retarget. */
    internal fun glideEnvelope(progress: Float): Float {
        val bell = sin(PI * progress.toDouble()).toFloat()
        return maxOf(bell, envelopeFrom * (1f - progress)).coerceIn(0f, 1f)
    }

    /** Returns live progress (`0f..1f`) for the active glide. */
    internal fun currentProgress(): Float = (if (pendingGlide) 0f else progress.value).coerceIn(0f, 1f)

    /** Clears transient glide geometry once settled or when animations are disabled. */
    internal fun clear() {
        fromRect = null
        targetKey = null
        pendingGlide = false
        isGliding = false
        pendingSlope = 0f
        envelopeFrom = 0f
    }
}

/** Remembers and drives the [ChatFolderPillGlideState] synchronized with [CHAT_FOLDER_TRANSITION_MILLIS]. */
@Composable
internal fun rememberChatFolderPillGlide(
    selectedKey: String,
    animationsEnabled: Boolean,
): ChatFolderPillGlideState {
    val state = remember { ChatFolderPillGlideState(selectedKey) }
    state.onSelectionChanged(selectedKey, animationsEnabled)
    val generation = state.glideGeneration
    LaunchedEffect(generation, animationsEnabled) {
        if (!animationsEnabled) {
            state.clear()
            state.progress.snapTo(1f)
            return@LaunchedEffect
        }
        if (!state.pendingGlide) return@LaunchedEffect
        state.progress.snapTo(0f)
        state.pendingGlide = false
        try {
            val easing = chatFolderRetargetEasing(state.pendingSlope)
            state.progress.animateTo(1f, tween(CHAT_FOLDER_TRANSITION_MILLIS, easing = easing))
        } finally {
            if (state.glideGeneration == generation) state.clear()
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
            val bellEnvelope = glide.glideEnvelope(p)
            drawRoundRect(
                color = tonalContainerColor.copy(alpha = GLIDE_LIGHT_FILL_ALPHA * bellEnvelope),
                topLeft = Offset(rect.left, top),
                size = Size(rect.width, chipHeight),
                cornerRadius = radius,
            )
        }
    }
