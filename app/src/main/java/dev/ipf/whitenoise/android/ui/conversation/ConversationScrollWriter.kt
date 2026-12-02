package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import dev.ipf.whitenoise.android.diagnostics.ChatViewportProbe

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
) : ConversationScrollWriter {
    override val firstVisibleItemIndex: Int
        get() = listState.firstVisibleItemIndex

    override fun requestTailOnNextMeasure(index: Int) {
        ChatViewportProbe.record("send-fast-write", always = true) {
            "target=$index first=${listState.firstVisibleItemIndex}:${listState.firstVisibleItemScrollOffset}"
        }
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
        animateScrollToItem(index, 0)
    }
}
