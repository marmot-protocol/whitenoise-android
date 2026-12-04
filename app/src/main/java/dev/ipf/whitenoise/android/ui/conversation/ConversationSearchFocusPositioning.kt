package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.core.ReplyNavigation
import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val SEARCH_FOCUS_LAYOUT_TIMEOUT_MILLIS = 1_500L

/**
 * Counts host pauses and foreground snapshot captures. A pause stops frames, so a search placement running
 * meanwhile can time out in the background; the count lets it tell that apart from a real failure.
 */
internal class ConversationHostInterruptions {
    /** Advances at every pause or capture and survives the corresponding restore's completion. */
    var revision: Long = 0L
        private set

    /** True from a host pause until its resume, including before the transcript first anchors. */
    var paused by mutableStateOf(false)
        private set

    fun interrupt() {
        revision++
    }

    fun pause() {
        revision++
        paused = true
    }

    fun resume() {
        paused = false
    }
}

internal suspend fun ConversationScrollCoordinator.placeSearchResultAcrossForegroundRestore(
    ownsNavigation: () -> Boolean,
    place: suspend () -> SearchResultPlacementOutcome,
): SearchResultPlacementOutcome {
    while (ownsNavigation()) {
        if (hostInterruptions.paused || foregroundRestoreInProgress) {
            snapshotFlow { hostInterruptions.paused || foregroundRestoreInProgress }.first { !it }
        }
        if (!ownsNavigation()) break
        val interruptionsBeforePlacement = hostInterruptions.revision
        val outcome = place()
        // A pause stops frames, so the settle timeout can expire in the background and report RETRY.
        val interruptible =
            outcome == SearchResultPlacementOutcome.SUPERSEDED || outcome == SearchResultPlacementOutcome.RETRY
        if (!interruptible || hostInterruptions.revision == interruptionsBeforePlacement) return outcome
    }
    return SearchResultPlacementOutcome.SUPERSEDED
}

/** Positions a global-search hit against the list's measured publication and clear reading viewport. */
internal class ConversationSearchFocusPositioning(
    private val controller: ConversationController,
    private val scrollCoordinator: ConversationScrollCoordinator,
    private val timelineViewport: ConversationTimelineViewport,
    private val currentTimelineListIndex: (String) -> Int?,
    private val geometryReady: (needsReplacementWindow: Boolean) -> Boolean,
) {
    /** Resumes a still-owned search if foreground restoration interrupted its scroll command. */
    suspend fun center(
        target: String,
        needsReplacementWindow: Boolean,
        ownsNavigation: () -> Boolean,
        isUnavailable: () -> Boolean,
    ): SearchResultPlacementOutcome =
        scrollCoordinator.placeSearchResultAcrossForegroundRestore(ownsNavigation) {
            placeInViewport(target, needsReplacementWindow, ownsNavigation, isUnavailable)
        }

    /** Keeps one scroll command in charge until the exact search row is laid out in the settled viewport. */
    private suspend fun placeInViewport(
        target: String,
        needsReplacementWindow: Boolean,
        ownsNavigation: () -> Boolean,
        isUnavailable: () -> Boolean,
    ): SearchResultPlacementOutcome {
        var landed: ConversationScrollAnchor? = null
        val completed =
            scrollCoordinator.programmaticJump(target, ConversationScrollReason.FocusMessage) {
                landed =
                    withTimeoutOrNull(SEARCH_FOCUS_LAYOUT_TIMEOUT_MILLIS) {
                        placeSearchResult(target, needsReplacementWindow, ownsNavigation)
                    }
            }
        val anchor = landed
        return when {
            !completed || !ownsNavigation() -> SearchResultPlacementOutcome.SUPERSEDED
            isUnavailable() -> SearchResultPlacementOutcome.UNAVAILABLE
            anchor == null -> SearchResultPlacementOutcome.RETRY
            else -> {
                scrollCoordinator.settleReadingAt(anchor)
                SearchResultPlacementOutcome.PLACED
            }
        }
    }

    /** The controller can publish a replacement before the list measures its rows, or while the IME is closing. */
    private suspend fun ConversationScrollCoordinator.ConversationScrollCommandScope.placeSearchResult(
        target: String,
        needsReplacementWindow: Boolean,
        ownsNavigation: () -> Boolean,
    ): ConversationScrollAnchor? {
        var placed: SearchResultPlacement? = null
        while (ownsNavigation()) {
            val row = if (geometryReady(needsReplacementWindow)) readSearchResultRow(target) else null
            if (row != null) {
                val placement = row.placement
                if (placed == placement && row.isReadable) {
                    return ConversationScrollAnchor(row.index, -requireNotNull(row.visibleItem).offset, row.key, target)
                }
                scrollToItem(row.index, placement.scrollOffset)
                placed = placement.takeIf { row.visibleItem != null }
            } else {
                placed = null
            }
            withFrameNanos { }
        }
        return null
    }

    /** Looks up the actual item key because the same index can name a different row in the old window. */
    @Suppress("ReturnCount") // Independent guards distinguish unpublished rows from unmeasured geometry.
    private fun readSearchResultRow(target: String): SearchResultRow? {
        val publication = controller.timeline
        if (!timelineViewport.hasMeasuredTimeline(publication)) return null
        val index = currentTimelineListIndex(target) ?: return null
        val key = publication.firstOrNull { it.record.messageIdHex == target }?.presentationId ?: return null
        val layout = timelineViewport.readingLayoutInfo()
        if (layout.viewportEndOffset <= layout.viewportStartOffset) return null
        val visibleItem = layout.visibleItemsInfo.firstOrNull { it.key == key && it.index == index && it.size > 0 }
        val senderGap = visibleItem?.let { timelineViewport.senderGapMeasurements[it.key] } ?: 0
        return SearchResultRow(index, key, layout, visibleItem, senderGap)
    }

    /** Signed reverse-list coordinates for the exact row, with the decorative sender gap excluded. */
    private data class SearchResultRow(
        val index: Int,
        val key: String,
        val layout: LazyListLayoutInfo,
        val visibleItem: LazyListItemInfo?,
        val senderGap: Int,
    ) {
        private val viewportHeight get() = layout.viewportEndOffset - layout.viewportStartOffset
        private val contentHeight get() = visibleItem?.let { (it.size - senderGap).coerceAtLeast(1) }

        val placement: SearchResultPlacement
            get() {
                val height = contentHeight
                val offset =
                    if (height != null && height > viewportHeight) {
                        ReplyNavigation.readingStartScrollOffset(layout.viewportEndOffset, height)
                    } else {
                        ReplyNavigation.centeredScrollOffset(viewportHeight, height) - layout.viewportStartOffset
                    }
                return SearchResultPlacement(index, key, layout.viewportStartOffset, layout.viewportEndOffset, offset)
            }

        val isReadable: Boolean
            get() {
                val item = visibleItem ?: return false
                val height = requireNotNull(contentHeight)
                val start = maxOf(item.offset, layout.viewportStartOffset)
                val end = minOf(item.offset + height, layout.viewportEndOffset)
                return end - start >= (minOf(height, viewportHeight) - 1).coerceAtLeast(1)
            }
    }

    private data class SearchResultPlacement(
        val index: Int,
        val key: String,
        val viewportStart: Int,
        val viewportEnd: Int,
        val scrollOffset: Int,
    )
}
