package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi

/** Observable raw window position, including IDs for rows hidden from the transcript. */
internal class ConversationPagePosition {
    var messageIds by mutableStateOf(emptyList<String>())
        private set

    /** Whether there is history before the oldest row held, which can be older than the window's first row. */
    var hasMoreBefore by mutableStateOf(false)
        private set
    var hasMoreAfter by mutableStateOf(false)
    private var missingRowsGeneration: Long = -1L
    private var missingRowsForGeneration: Set<String> = emptySet()

    /** Notes rows confirmed missing during [windowGeneration] so a window already in preparation drops them. */
    fun noteMissingRows(
        windowGeneration: Long,
        messageIds: Set<String>,
    ) {
        if (messageIds.isEmpty()) return
        missingRowsForGeneration =
            if (missingRowsGeneration == windowGeneration) {
                missingRowsForGeneration + messageIds
            } else {
                messageIds.toSet()
            }
        missingRowsGeneration = windowGeneration
    }

    /** Returns and clears the rows confirmed missing while [windowGeneration] was preparing, or empty if none. */
    fun consumeMissingRowsFor(windowGeneration: Long): Set<String> {
        if (missingRowsForGeneration.isEmpty()) return emptySet()
        val missing = if (windowGeneration <= missingRowsGeneration) missingRowsForGeneration else emptySet()
        missingRowsForGeneration = emptySet()
        missingRowsGeneration = -1L
        return missing
    }

    /**
     * Publishes a page and reports whether the newest boundary moved or gained more history. A page behind held rows
     * ([keepsRowsBefore]) only says that something is before itself, which those rows are, so the last answer about
     * what lies before them stays.
     */
    fun publish(
        page: TimelinePageFfi,
        precomputedMessageIds: List<String>? = null,
        keepsRowsBefore: Boolean = false,
    ): Boolean {
        val nextIds = precomputedMessageIds ?: page.messages.map(TimelineMessageRecordFfi::messageIdHex)
        val newerEdgeChanged = nextIds.lastOrNull() != messageIds.lastOrNull() || (page.hasMoreAfter && !hasMoreAfter)
        messageIds = nextIds
        if (!keepsRowsBefore) hasMoreBefore = page.hasMoreBefore
        hasMoreAfter = page.hasMoreAfter
        return newerEdgeChanged
    }

    /** Notes that the oldest rows held were dropped to save memory and can be paged in again. */
    fun onOldestRowsEvicted() {
        hasMoreBefore = true
    }

    /** Drops the retired window's IDs while retaining the last known pagination flags. */
    fun clearMessageIds() {
        messageIds = emptyList()
        missingRowsForGeneration = emptySet()
        missingRowsGeneration = -1L
    }
}

/** Records the committed position and renews forward demand only for a changed edge or generation. */
@Suppress("LongParameterList")
internal fun ConversationController.commitPagePosition(
    page: TimelinePageFfi,
    prepared: PreparedWindowApply,
    updatePagination: Boolean,
    replaceWindow: Boolean,
    previousFrame: ConversationWindowFrame?,
    nextFrame: ConversationWindowFrame?,
) {
    val revision = nextFrame?.revision
    val newWindow = revision != null && revision.generation != previousFrame?.revision?.generation
    val newerEdgeChanged =
        updatePagination && window.pagePosition.publish(page, prepared.rawMessageIds, prepared.keepsRowsBefore)
    automaticPaging.onPageApplied(replaceWindow, revision, renewNewerDemand = newWindow || newerEdgeChanged)
}

/**
 * Drops rows confirmed missing during [preparationGeneration] from [prepared] before commit, so an older window
 * already in preparation cannot reinsert a removed row or retire its pending removal notice.
 */
internal fun ConversationController.excludeConfirmedMissingRows(
    prepared: PreparedWindowApply,
    preparationGeneration: Long,
): PreparedWindowApply {
    val missingIds = window.pagePosition.consumeMissingRowsFor(preparationGeneration)
    if (missingIds.isEmpty() || prepared.rows.none { it.record.messageIdHex in missingIds }) return prepared
    val rows = prepared.rows.filterNot { it.record.messageIdHex in missingIds }
    val frameDelta =
        prepared.preparedFrameDelta?.let { delta ->
            delta.copy(
                reactionReferenceChanges = delta.reactionReferenceChanges - missingIds,
                changedMentionsViewer = delta.changedMentionsViewer.filterKeys { it !in missingIds },
            )
        }
    return prepared.copy(
        rows = rows,
        departedIds = prepared.departedIds - missingIds,
        authoritativeOrder = prepared.authoritativeOrder.filterKeys { it !in missingIds },
        records = rows.map(PreparedWindowRow::record),
        rawMessageIds = prepared.rawMessageIds.filterNot { it in missingIds },
        rowsNeedingProjection = prepared.rowsNeedingProjection.filterNot { it.record.messageIdHex in missingIds },
        projectedRowIds = prepared.projectedRowIds.filterTo(linkedSetOf()) { it !in missingIds },
        changedAuthoritativeOrder = prepared.changedAuthoritativeOrder.filterKeys { it !in missingIds },
        recordsNeedingMarkdownHydration =
            prepared.recordsNeedingMarkdownHydration.filterNot { it.messageIdHex in missingIds },
        preparedFrameDelta = frameDelta,
        compactedIndexSnapshot = null,
    )
}
