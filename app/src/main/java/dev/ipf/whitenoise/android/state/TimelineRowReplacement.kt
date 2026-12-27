package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.MessageProjector

/** Whether the current publication captures the projected indexes before any new row writes. */
internal val ConversationController.publishedTimelineMatchesIndexRevision: Boolean
    get() = publishedTimelineIndexRevision == timelineIndexRevision.value

/** Captures the published base only when an extending window moves no row, whether or not it updates some. */
internal fun ConversationController.captureRowReplacementBase(
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
    fastExtend: Boolean,
): UniqueTimelineList? {
    val movesNoRow = commitPlan.departedIds.isEmpty() && prepared.changedAuthoritativeOrder.isEmpty()
    val eligible = fastExtend && movesNoRow
    return if (eligible && publishedTimelineMatchesIndexRevision && hasReplaceablePublishedMembership()) {
        timeline as? UniqueTimelineList
    } else {
        null
    }
}

/**
 * Replaces changed authoritative rows while retaining the published order, anchor keys, and lineage. A window that
 * changes no row, like the one after a read mark or a draft, keeps the publication it would only repeat.
 */
internal fun ConversationController.tryPublishWindowRowReplacements(
    updatedRowIds: Set<String>,
    base: UniqueTimelineList?,
): Boolean {
    val current =
        base?.takeIf { candidate ->
            val cleanPublication = timeline === candidate && hasReplaceablePublishedMembership()
            // Reading the list also starts its recovery when it cannot be read, so an unchanged window reads it too.
            cleanPublication &&
                appState.hiddenMessageIdsInGroupOrNull(conversationAccountRef, group.groupIdHex)?.isEmpty() == true
        } ?: return false
    if (updatedRowIds.isEmpty()) {
        // A pending forward checks its off-window sources again after any window, so a skipped one still counts.
        return publicationIsCurrent().also { skipped -> if (skipped) timelineVersioned.noteUnchangedWrite() }
    }
    val next = replaceWindowRows(current, updatedRowIds) ?: return false

    publishTimelineSnapshot(
        nextTimeline = next,
        mayContainHiddenRows = timelineItemsById.maybeHiddenRowCount > 0,
        mayHaveRetentionExpiries = false,
        anchorKeys = publishedTimelineAnchorKeys,
        publishMode = TimelinePublishMode.ROWS_REPLACED_IN_PLACE,
    )
    loggedTimelineOrderingInversionPairs = emptySet()
    return true
}

/** Whether publishing again would show the same rows and leave no earlier withholding of them to clear. */
private fun ConversationController.publicationIsCurrent(): Boolean =
    publishedTimelineMatchesIndexRevision && !appState.isTimelineWithheld(conversationAccountRef, group.groupIdHex)

/** Builds the new list only when every updated row still occupies its original slot. */
private fun ConversationController.replaceWindowRows(
    base: UniqueTimelineList,
    updatedRowIds: Set<String>,
): UniqueTimelineList? {
    var next = base
    for (id in updatedRowIds) {
        val replacement = timelineItemsById["msg:$id"]?.takeUnless { id in editsByTarget }
        val index = replacement?.let { findReplaceableRowIndex(base, it) }
        if (replacement == null || index == null) return null
        next = next.withReplaced(index, replacement)
    }
    return next
}

/** Finds the row by stable ordinal without scanning the retained window. */
private fun findReplaceableRowIndex(
    base: UniqueTimelineList,
    replacement: TimelineMessage,
): Int? {
    val ordinal = replacement.authoritativeOrder ?: return null
    val index = base.binarySearch { compareValues(it.authoritativeOrder, ordinal) }
    return index.takeIf {
        val existing = base.getOrNull(index) ?: return@takeIf false
        val sameIdentity =
            existing.id == replacement.id &&
                existing.record.messageIdHex == replacement.record.messageIdHex &&
                existing.presentationId == replacement.presentationId
        sameIdentity && !existing.requiresFullRowPublication() && !replacement.requiresFullRowPublication()
    }
}

/** Checks membership before and after the commit, including eviction and transient overlays. */
private fun ConversationController.hasReplaceablePublishedMembership(): Boolean {
    val size = timeline.size
    val complete = timelineRecords.size == size && timelineItemsById.size == size && timelineOrder.size == size
    val noPendingRemoval = pendingTimelineRemovedMessageIds.isEmpty() && deletedMessageIds.isEmpty()
    return complete && noPendingRemoval && hasSteadyAuthoritativeTailState() && !publishPending
}

/** Edit targets, control edits and deletion or invalidation changes use the full publication. */
private fun TimelineMessage.requiresFullRowPublication(): Boolean {
    val projection = projected ?: return true
    val edit = projection.edit != null || MessageProjector.isEdit(record)
    return edit || projection.deleted || projection.invalidationStatus != null
}
