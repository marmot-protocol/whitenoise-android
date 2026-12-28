package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.core.ReplyNavigation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val SEARCH_FOCUS_LAYOUT_TIMEOUT_MILLIS = 1_500L

internal suspend fun ConversationScrollCoordinator.placeSearchResultAcrossForegroundRestore(
    ownsNavigation: () -> Boolean,
    place: suspend () -> SearchResultPlacementOutcome,
): SearchResultPlacementOutcome =
    retryAcrossHostInterruptions(
        ownsNavigation = ownsNavigation,
        interruptible = { it == SearchResultPlacementOutcome.SUPERSEDED || it == SearchResultPlacementOutcome.RETRY },
        superseded = SearchResultPlacementOutcome.SUPERSEDED,
        attempt = place,
    )

/**
 * Runs one search-landing step while the app is in front and its viewport is settled. A pause stops frames, so a
 * step that spanned one can time out or find its window not ready in the background; that result is discarded and
 * the step runs again after resume. A failure without an interruption is returned as it is.
 */
internal suspend fun <T> ConversationScrollCoordinator.retryAcrossHostInterruptions(
    ownsNavigation: () -> Boolean,
    interruptible: (T) -> Boolean,
    superseded: T,
    attempt: suspend () -> T,
): T {
    while (ownsNavigation()) {
        if (hostInterruptions.paused || foregroundRestoreInProgress) {
            snapshotFlow { hostInterruptions.paused || foregroundRestoreInProgress }.first { !it }
        }
        if (!ownsNavigation()) break
        val interruptionsBefore = hostInterruptions.revision
        val outcome = attempt()
        if (!interruptible(outcome) || hostInterruptions.revision == interruptionsBefore) return outcome
    }
    return superseded
}

/**
 * Lets a search landing choose where the messages it loads are first laid out. The list would otherwise compose a
 * screen of rows at its old position, only for the landing to replace them a frame or more later (#5950).
 */
internal class SearchResultFirstMeasure {
    private var place: (() -> Boolean)? = null

    /** Runs [landing], calling [place] before each measure of new messages until it returns true. */
    suspend fun during(
        place: () -> Boolean,
        landing: suspend () -> Unit,
    ) {
        this.place = place
        try {
            landing()
        } finally {
            if (this.place === place) this.place = null
        }
    }

    /** New messages were composed and the list is about to measure them. */
    fun onMessagesComposed() {
        if (place?.invoke() == true) place = null
    }
}

/** Runs the pending search placement once [timeline] is composed, which is before the list measures it. */
@Composable
@Suppress("FunctionNaming")
internal fun PlaceSearchResultOnFirstMeasure(
    firstMeasure: SearchResultFirstMeasure,
    timeline: List<TimelineMessage>,
) {
    val composed = remember(firstMeasure) { mutableStateOf<List<TimelineMessage>?>(null, referentialEqualityPolicy()) }
    SideEffect {
        if (composed.value !== timeline) {
            composed.value = timeline
            firstMeasure.onMessagesComposed()
        }
    }
}

/** Positions a global-search hit against the list's measured publication and clear reading viewport. */
internal class ConversationSearchFocusPositioning(
    private val controller: ConversationController,
    private val scrollCoordinator: ConversationScrollCoordinator,
    private val timelineViewport: ConversationTimelineViewport,
    private val currentTimelineListIndex: (String) -> Int?,
    private val geometryReady: (needsReplacementWindow: Boolean) -> Boolean,
) {
    /**
     * Asks for [target] around the middle of the next measure, and returns whether the request is settled. Its height
     * is unknown until then, so [center] still corrects the position.
     */
    fun placeOnFirstMeasure(
        target: String,
        ownsNavigation: () -> Boolean,
    ): Boolean {
        if (!ownsNavigation()) return true
        val index = currentTimelineListIndex(target) ?: return false
        val layout = timelineViewport.readingLayoutInfo()
        val viewportHeight = layout.viewportEndOffset - layout.viewportStartOffset
        val offset = ReplyNavigation.centeredScrollOffset(viewportHeight) - layout.viewportStartOffset
        scrollCoordinator.requestSearchResultOnNextMeasure(index, offset)
        return true
    }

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
