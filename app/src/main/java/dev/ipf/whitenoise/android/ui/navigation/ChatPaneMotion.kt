package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.withTransitionClock
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The divider's path across a frame [width] pixels wide whose side-by-side layout is [split]. Positions are where the
 * chat list ends, in pixels from the start edge, so right to left needs no case of its own.
 */
internal data class ChatPaneTrack(
    val width: Int,
    val split: ChatPaneSplit,
) {
    private val gap = split.conversationStart - split.listWidth

    /** Where the chat list ends with the divider resting at [stop]. The divider itself is off screen at both ends. */
    fun listEnd(stop: ChatPaneStop): Int =
        when (stop) {
            ChatPaneStop.ListOnly -> width
            ChatPaneStop.Both -> split.listWidth
            ChatPaneStop.ConversationOnly -> -gap
        }

    /** Where the conversation starts while the list ends at [listEnd]. */
    fun conversationStart(listEnd: Int): Int = listEnd + gap

    /** The stop among [offered] that is nearest to a divider released at [listEnd]. */
    fun nearest(
        listEnd: Float,
        offered: List<ChatPaneStop>,
    ): ChatPaneStop = offered.minBy { abs(listEnd(it) - listEnd) }

    /**
     * Where a control [size] pixels wide starts when centred on the divider, kept [margin] pixels inside the frame's
     * [startInset] and [endInset], so the handle is still whole and reachable with the divider off screen.
     */
    fun controlStart(
        listEnd: Int,
        size: Int,
        startInset: Int,
        endInset: Int,
        margin: Int = 0,
    ): Int {
        val first = startInset + margin
        val last = width - endInset - margin - size
        return (listEnd + (gap - size) / 2).coerceIn(first, maxOf(first, last))
    }
}

/**
 * The divider's live position. Only layout, drawing and gestures read it, so a drag never recomposes either pane.
 * At rest the position follows [restingAt], so a resized window needs no correction.
 */
@Stable
internal class ChatPaneMotion(
    initial: ChatPaneStop,
) {
    /** The stop the divider rests at, or rested at before the current move. */
    var restingAt by mutableStateOf(initial)
        private set

    /** True while a finger holds the divider. */
    var dragging by mutableStateOf(false)
        private set

    /** Counts the times a finger let go, so a drag that starts and ends within one frame still settles. */
    var releases by mutableIntStateOf(0)
        private set

    /** Where the list ends during a move, or NaN at rest. */
    private var position by mutableFloatStateOf(Float.NaN)

    /** True while one full-width pane covers or uncovers the other, when both keep the width of the window. */
    private var sweeping by mutableStateOf(false)

    /** The latest measured path. Written by layout and never observed: every move starts from it. */
    private var track: ChatPaneTrack? = null

    private val moving: Boolean get() = !position.isNaN()

    /** Pixels between the list's end and the frame's end, without a limit at rest unless the list fills the frame. */
    private val roomAfterList by derivedStateOf { roomBeside(ChatPaneStop.ListOnly) { it.width - listEnd(it) } }

    /** Pixels between the frame's start and the conversation, without a limit at rest unless it fills the frame. */
    private val roomBeforeConversation by
        derivedStateOf { roomBeside(ChatPaneStop.ConversationOnly) { it.conversationStart(listEnd(it)) } }

    /** Room beside a pane that fills the frame at [alone]. It stops changing well before insets stop mattering. */
    private fun roomBeside(
        alone: ChatPaneStop,
        room: (ChatPaneTrack) -> Int,
    ): Int {
        val path = track
        return when {
            path == null || !moving -> if (restingAt == alone) 0 else Int.MAX_VALUE
            sweeping -> 0
            else -> room(path).coerceIn(0, path.width / INSET_ROOM_DIVISOR)
        }
    }

    /** Records the measured [path] and returns where the list ends on it now. */
    fun measuredListEnd(path: ChatPaneTrack): Int {
        track = path
        return listEnd(path)
    }

    private fun listEnd(path: ChatPaneTrack): Int = if (moving) position.roundToInt() else path.listEnd(restingAt)

    /** The width to measure the list at while [visible] pixels show. It never gets narrower than beside a chat. */
    fun listContentWidth(
        path: ChatPaneTrack,
        visible: Int,
    ): Int = if (sweeping) path.width else maxOf(visible, path.split.listWidth)

    /** The width to measure the conversation at while [visible] pixels show, at least its width beside the list. */
    fun conversationContentWidth(
        path: ChatPaneTrack,
        visible: Int,
    ): Int = if (sweeping) path.width else maxOf(visible, path.width - path.split.conversationStart)

    /** A finger took the divider, wherever a running move had brought it. */
    fun beginDrag() {
        val path = track ?: return
        if (!moving) position = path.listEnd(restingAt).toFloat()
        sweeping = false
        dragging = true
    }

    /** Moves the divider by [delta] pixels towards the end, between the outermost [offered] stops. */
    fun dragBy(
        delta: Float,
        offered: List<ChatPaneStop>,
    ) {
        val path = track ?: return
        if (!dragging || offered.isEmpty()) return
        val ends = offered.map { path.listEnd(it).toFloat() }
        position = (position + delta).coerceIn(ends.min(), ends.max())
    }

    /** Whether a held divider leaves no part of the conversation in the frame. */
    val hidesConversation: Boolean
        get() = track?.let { dragging && it.conversationStart(listEnd(it)) >= it.width } == true

    /** Lets go and returns the nearest [offered] stop, or null when nothing was held. */
    fun endDrag(offered: List<ChatPaneStop>): ChatPaneStop? {
        val path = track
        if (!dragging) return null
        dragging = false
        releases += 1
        return if (path == null || offered.isEmpty()) null else path.nearest(position, offered)
    }

    /** Brings the divider to rest at [target], moving there when [animate] is set and it is not there already. */
    suspend fun settle(
        target: ChatPaneStop,
        animate: Boolean,
    ) {
        if (dragging) return
        val path = track
        val release = releases
        // A finger can take the divider, and let go of it again, before this animation is cancelled.
        val untouched = { !dragging && releases == release }
        val alreadyThere = !moving && restingAt == target
        if (path != null && animate && !alreadyThere) {
            val from = if (moving) position else path.listEnd(restingAt).toFloat()
            val betweenFullPanes = if (moving) sweeping else restingAt != ChatPaneStop.Both
            sweeping = betweenFullPanes && target != ChatPaneStop.Both
            position = from
            val closing = sweeping && target == ChatPaneStop.ListOnly
            val spec = (if (closing) SurfaceMotion.Close else SurfaceMotion.Open).spec<Float>()
            withTransitionClock {
                Animatable(from).animateTo(path.listEnd(target).toFloat(), spec) {
                    if (untouched()) position = value
                }
            }
            if (!untouched()) return
        }
        restingAt = target
        position = Float.NaN
        sweeping = false
    }

    /** The part of [insets] that lies beyond the pane's neighbour, which the list ([list]) or the chat must not pad. */
    fun neighbourInsets(
        insets: WindowInsets,
        list: Boolean,
    ): WindowInsets = NeighbourInsets(insets, endSide = list) { if (list) roomAfterList else roomBeforeConversation }

    /** Draws the list only up to the divider while the conversation slides over it. */
    fun clipList(modifier: Modifier): Modifier =
        modifier.drawWithContent {
            val path = track
            if (path == null || !moving) {
                drawContent()
            } else {
                val visible = listEnd(path).toFloat().coerceIn(0f, size.width)
                val ltr = layoutDirection == LayoutDirection.Ltr
                clipRect(
                    left = if (ltr) 0f else size.width - visible,
                    right = if (ltr) visible else size.width,
                ) { this@drawWithContent.drawContent() }
            }
        }

    private companion object {
        /** No camera cutout or navigation bar takes a quarter of a window that has room for two panes. */
        const val INSET_ROOM_DIVISOR = 4
    }
}

/** One horizontal side of [base], limited to the [room] the neighbouring pane takes there. */
private class NeighbourInsets(
    private val base: WindowInsets,
    private val endSide: Boolean,
    private val room: () -> Int,
) : WindowInsets {
    /** The covered part of the left inset, when the neighbour is on the left. */
    override fun getLeft(
        density: Density,
        layoutDirection: LayoutDirection,
    ): Int {
        val neighbourOnLeft = endSide == (layoutDirection == LayoutDirection.Rtl)
        return if (neighbourOnLeft) minOf(base.getLeft(density, layoutDirection), room()) else 0
    }

    /** The covered part of the right inset, when the neighbour is on the right. */
    override fun getRight(
        density: Density,
        layoutDirection: LayoutDirection,
    ): Int {
        val neighbourOnRight = endSide == (layoutDirection == LayoutDirection.Ltr)
        return if (neighbourOnRight) minOf(base.getRight(density, layoutDirection), room()) else 0
    }

    /** Neither pane covers the other's top. */
    override fun getTop(density: Density): Int = 0

    /** Neither pane covers the other's bottom. */
    override fun getBottom(density: Density): Int = 0
}
