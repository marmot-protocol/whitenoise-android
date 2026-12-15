package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

internal interface ConversationScrollWriter {
    val firstVisibleItemIndex: Int

    /** How many rows a measured viewport can traverse without replacing the whole list in one snap. */
    val nearbyWindowRows: Int get() = 0

    /** Bypasses stable-key anchoring for the next native measure, if the writer supports it. */
    fun requestTailOnNextMeasure(index: Int) = Unit

    suspend fun scrollToItem(
        index: Int,
        scrollOffset: Int = 0,
    )

    suspend fun animateScrollToItem(
        index: Int,
        scrollOffset: Int = 0,
    )

    /** Reaches the physical end of [index], including when that item exceeds the viewport. */
    suspend fun scrollToTail(index: Int) {
        scrollToItem(index)
    }

    /** Animated counterpart of [scrollToTail]. */
    suspend fun animateScrollToTail(index: Int) {
        animateScrollToItem(index)
    }
}

/** The only implementation that writes the Compose list state. */
internal class LazyListConversationScrollWriter(
    private val listState: LazyListState,
    private val evidenceSink: ConversationScrollEvidenceSink? = null,
    private val cacheWindow: ConversationListCacheWindow? = null,
) : ConversationScrollWriter {
    override val firstVisibleItemIndex: Int
        get() = listState.firstVisibleItemIndex

    override fun requestTailOnNextMeasure(index: Int) {
        listState.requestScrollToItem(index)
    }

    override suspend fun scrollToItem(
        index: Int,
        scrollOffset: Int,
    ) {
        evidenceSink?.onWrite(
            ConversationScrollWriteEvidence(
                animated = false,
                index = index,
                offsetPx = scrollOffset,
            ),
        )
        listState.scrollToItem(index, scrollOffset)
    }

    override suspend fun animateScrollToItem(
        index: Int,
        scrollOffset: Int,
    ) {
        evidenceSink?.onWrite(
            ConversationScrollWriteEvidence(
                animated = true,
                index = index,
                offsetPx = scrollOffset,
            ),
        )
        val display = coroutineContext[MonotonicFrameClock]
        val distance = abs(index - firstVisibleItemIndex)
        if (display != null && distance > MAX_ANIMATED_SCROLL_ITEMS && distance <= nearbyWindowRows) {
            val clock = TailScrollClock(display, WINDOW_STEP_NANOS, WINDOW_EXTENSION_NANOS)
            withContext(clock) { listState.animateScrollToItem(index, scrollOffset) }
        } else {
            listState.animateScrollToItem(index, scrollOffset)
        }
    }

    /**
     * A dense transcript can put two screens of short text within a few dozen rows. A preposition
     * snap replaces every visible bubble in one measure. Let the native animation expose them
     * progressively, bounding catch-up when a new row takes longer than one display interval.
     */
    override val nearbyWindowRows: Int
        get() = minOf(listState.layoutInfo.visibleItemsInfo.size * 2, MAX_WINDOW_ROWS)

    /**
     * Reaches the physical newest edge of [index] in one write.
     *
     * The transcript is reversed, so a zero scroll offset already lands the
     * row's newest edge against the composer however tall the row is. The old
     * forward layout needed a measured second pass to scroll through an
     * oversized final row; that no longer has anything to correct.
     */
    override suspend fun scrollToTail(index: Int) {
        scrollToItem(index, 0)
    }

    /** Animates to the physical newest edge of [index]; see [scrollToTail]. */
    override suspend fun animateScrollToTail(index: Int) {
        cacheWindow?.retainTail { animateTail(index) } ?: animateTail(index)
    }

    private suspend fun animateTail(index: Int) {
        val clock = coroutineContext[MonotonicFrameClock]
        if (clock == null) {
            animateScrollToItem(index, 0)
        } else {
            withContext(TailScrollClock(clock)) { animateScrollToItem(index, 0) }
        }
    }

    private companion object {
        const val MAX_WINDOW_ROWS = 32

        // Longer travel exposes more new messages in each spring step. Leave short jumps at display speed.
        const val WINDOW_STEP_NANOS = 17_000_000L
        const val WINDOW_EXTENSION_NANOS = 120_000_000L
    }
}

/**
 * The first measurement of a newly exposed message can consume several display frames.
 * Limit the distance the spring catches up in a single draw during its steep initial travel.
 * Only the current reply or newest command sees the adjusted play time. Drags, flings, far snaps
 * and the rest of the window still use their original clock.
 */
internal class TailScrollClock(
    private val display: MonotonicFrameClock,
    private val stepNanos: Long = STEP_NANOS,
    private val maxExtensionNanos: Long = MAX_EXTENSION_NANOS,
) : MonotonicFrameClock {
    private var previous: Long? = null
    private var skipped = 0L

    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R =
        display.withFrameNanos { time ->
            val gap = time - (previous ?: time)
            previous = time
            // Bound the total extension even on a chronically slow device. A resume must still settle.
            val excess = (gap - stepNanos).coerceAtLeast(0L)
            skipped = (skipped + excess).coerceAtMost(maxExtensionNanos)
            onFrame(time - skipped)
        }

    private companion object {
        const val STEP_NANOS = 22_000_000L
        const val MAX_EXTENSION_NANOS = 96_000_000L
    }
}
