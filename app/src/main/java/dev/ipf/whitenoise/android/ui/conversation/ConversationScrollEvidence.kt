package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.state.ConversationController

/** One measured lazy-list item in a conversation viewport evidence snapshot. */
internal data class ConversationVisibleItemEvidence(
    val index: Int,
    val key: String,
    val offsetPx: Int,
    val sizePx: Int,
)

/** Immutable viewport evidence emitted only when a diagnostic sink is installed. */
internal data class ConversationViewportEvidence(
    val captureRevision: Long,
    val accountRef: String?,
    val mode: ConversationScrollMode,
    val anchor: ConversationScrollAnchor,
    val viewportStartOffsetPx: Int,
    val viewportEndOffsetPx: Int,
    val viewportHeightPx: Int,
    val canScrollForward: Boolean,
    /**
     * Whether the list can still travel toward index zero. The transcript is a reversed list, so that
     * end holds the newest message: this is false exactly when the tail is physically reached, while
     * [canScrollForward] stays true for as long as there is older history to walk back through.
     */
    val canScrollBackward: Boolean,
    val visibleItems: List<ConversationVisibleItemEvidence>,
)

/** Streams viewport evidence to the scroll evidence sink while one is attached. */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun ConversationTimelineViewport.ConversationViewportEvidenceEffect(
    listState: LazyListState,
    controller: ConversationController,
    scrollEvidenceSink: ConversationScrollEvidenceSink?,
    scrollCoordinator: ConversationScrollCoordinator,
    currentScrollAnchor: () -> ConversationScrollAnchor,
) {
    val viewportCaptureRevision = scrollEvidenceSink?.viewportCaptureRevision?.value ?: 0L
    val accountRef = controller.boundAccountRef
    LaunchedEffect(listState, controller, scrollEvidenceSink, viewportCaptureRevision) {
        val sink = scrollEvidenceSink ?: return@LaunchedEffect
        snapshotFlow {
            val layoutInfo = readingLayoutInfo()
            ConversationViewportEvidence(
                captureRevision = viewportCaptureRevision,
                accountRef = accountRef,
                mode = scrollCoordinator.mode,
                anchor = currentScrollAnchor(),
                viewportStartOffsetPx = layoutInfo.viewportStartOffset,
                viewportEndOffsetPx = layoutInfo.viewportEndOffset,
                viewportHeightPx = layoutInfo.viewportSize.height,
                canScrollForward = listState.canScrollForward,
                canScrollBackward = listState.canScrollBackward,
                visibleItems =
                    layoutInfo.visibleItemsInfo.map { visible ->
                        ConversationVisibleItemEvidence(
                            index = visible.index,
                            key = visible.key.toString(),
                            offsetPx = visible.offset,
                            sizePx = visible.size,
                        )
                    },
            )
        }.collect(sink::onViewport)
    }
}

/** A write requested through the conversation's sole lazy-list writer. */
internal data class ConversationScrollWriteEvidence(
    val animated: Boolean,
    val index: Int,
    val offsetPx: Int,
)

/**
 * Opt-in evidence sink for deterministic conversation viewport regressions.
 *
 * Production leaves this local unset, so observation performs no list reads or
 * callbacks in the normal conversation path. Snapshots contain stable message
 * identifiers and must remain in-memory test evidence rather than logs.
 */
internal interface ConversationScrollEvidenceSink {
    /** Optional test-owned revision whose increments request a phase-bound viewport sample. */
    val viewportCaptureRevision: State<Long>?
        get() = null

    /** Receives one measured production viewport without persisting its identifiers. */
    fun onViewport(snapshot: ConversationViewportEvidence)

    /** Receives one command at the list writer boundary. */
    fun onWrite(write: ConversationScrollWriteEvidence)
}

/** Optional diagnostic observer; null keeps production scrolling free of test callbacks. */
internal val LocalConversationScrollEvidenceSink =
    staticCompositionLocalOf<ConversationScrollEvidenceSink?> { null }
