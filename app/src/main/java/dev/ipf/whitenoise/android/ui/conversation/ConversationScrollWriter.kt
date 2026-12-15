package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal interface ConversationScrollWriter {
    val firstVisibleItemIndex: Int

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
        listState.animateScrollToItem(index, scrollOffset)
    }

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
}

/**
 * The first measurement of a newly exposed message can consume several display frames.
 * Limit the distance the spring catches up in a single draw during its steep initial travel.
 * Keep using the real display callbacks. Only this near-tail command sees the adjusted play time.
 * Drags, flings, far snaps and the rest of the window still use their original clock.
 */
internal class TailScrollClock(
    private val display: MonotonicFrameClock,
) : MonotonicFrameClock {
    private var previous: Long? = null
    private var skipped = 0L

    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R =
        display.withFrameNanos { time ->
            val gap = time - (previous ?: time)
            previous = time
            // Bound the total extension even on a chronically slow device. A resume must still settle.
            val excess = (gap - STEP_NANOS).coerceAtLeast(0L)
            skipped = (skipped + excess).coerceAtMost(MAX_EXTENSION_NANOS)
            onFrame(time - skipped)
        }

    private companion object {
        const val STEP_NANOS = 22_000_000L
        const val MAX_EXTENSION_NANOS = 96_000_000L
    }
}
