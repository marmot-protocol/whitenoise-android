package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi

/** Computes reaction, mention-classification, and reactor deltas between [previous] and [next] off-main. */
internal fun prepareWindowFrameDelta(
    previous: ConversationWindowFrame?,
    next: ConversationWindowFrame,
): PreparedWindowFrameDelta = prepareWindowReferenceDelta(previous?.references, next.references)

/** Computes reaction, mention-classification, and reactor deltas between two message-reference maps. */
internal fun prepareWindowReferenceDelta(
    previous: Map<String, ConversationMessageReferencesFfi>?,
    next: Map<String, ConversationMessageReferencesFfi>,
): PreparedWindowFrameDelta {
    val reactionChanges = linkedSetOf<String>()
    val changedMentions = linkedMapOf<String, Boolean>()
    val reactors = linkedSetOf<String>()
    next.forEach { (messageIdHex, references) ->
        val prev = previous?.get(messageIdHex)
        if (prev?.reactions != references.reactions) {
            reactionChanges += messageIdHex
            references.reactions.items.forEach { item -> reactors.addAll(item.reactors) }
        }
        if (prev == null || prev.mentionsViewer != references.mentionsViewer) {
            changedMentions[messageIdHex] = references.mentionsViewer
        }
    }
    return PreparedWindowFrameDelta(
        reactionReferenceChanges = reactionChanges,
        changedMentionsViewer = changedMentions,
        newReactors = if (reactors.isEmpty()) emptyList() else reactors.toList(),
    )
}

/** Captures [ConversationController.currentWindowApplySnapshot] together with its main-thread duration. */
internal fun ConversationController.captureTimedWindowSnapshot(nanoTime: () -> Long): Pair<WindowApplySnapshot, Long> {
    val startedAt = nanoTime()
    val snapshot = currentWindowApplySnapshot()
    return snapshot to (nanoTime() - startedAt).coerceAtLeast(0L)
}

/** True when read/send-retention maps must be scanned against the live window instead of skipped. */
internal fun ConversationController.needsReadAnchorWindowRetain(
    fastExtend: Boolean,
    departedIds: Set<String>,
    hadOptimisticMessages: Boolean,
): Boolean {
    val hadRemovalOrOptimistic = departedIds.isNotEmpty() || hadOptimisticMessages || optimisticMessages.isNotEmpty()
    return !fastExtend || hadRemovalOrOptimistic
}

/** Finalizes overlays, retention, window-frame installation, index snapshot, and reaction tallies on commit. */
@Suppress("LongParameterList") // Single commit-tail coordination helper extracted from ConversationController.
internal fun ConversationController.finalizePreparedWindowCommit(
    snapshot: WindowApplySnapshot,
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
    fastExtend: Boolean,
    previousFrame: ConversationWindowFrame?,
    nextFrame: ConversationWindowFrame?,
) {
    pruneConfirmedOptimisticMessages()
    val evictedIds = pruneRetainedTimelineRows(prepared)
    updateCachedIndexSnapshotAfterCommit(snapshot, prepared, commitPlan, fastExtend, evictedIds)
    val needsFullSidecarPrune =
        prepared.mode == WindowApplyMode.REPLACE ||
            commitPlan.departedIds.isNotEmpty() ||
            (cachedWindowIndexSnapshot == null && evictedIds.isEmpty())
    val reactionReferenceChanges =
        installWindowFrame(
            frame = nextFrame,
            previousFrame = previousFrame,
            preparedDelta = prepared.preparedFrameDelta,
            pruneRetained = needsFullSidecarPrune,
            evictedMessageIds = evictedIds,
        )
    reactionState.pruneConfirmedOptimisticReactions()
    // A replacement invalidates every tally. An extension updates changed rows and reaction references (#2990).
    if (prepared.mode == WindowApplyMode.REPLACE) {
        reactionState.recomputeReactions()
    } else {
        reactionState.recomputeReactions(commitPlan.touchedIds + reactionReferenceChanges)
    }
    if (!messageByIdAlreadyMatchesWindow(fastExtend)) messageById.retainTimelineWindow()
    optimisticEdits.retainTimelineWindow()
}

/** Records an inbound-visible host performance attempt when a prepared batch includes a new inbound row. */
internal fun ConversationController.recordInboundVisibleAttemptIfNeeded(
    inboundAttemptStartedAtElapsedMs: Long?,
    prepared: PreparedWindowApply,
) {
    if (inboundAttemptStartedAtElapsedMs == null || !prepared.hasNewInboundRecord) return
    inboundVisibleHostAttempt.replace(
        appState.beginHostPerformance(
            HostPerformanceOperationFfi.INBOUND_MESSAGE_VISIBLE,
            inboundAttemptStartedAtElapsedMs,
        ),
    )
    inboundVisibleHostGeneration += 1
}

/** Updates [ConversationController.cachedWindowIndexSnapshot] in O(delta), or clears it on eviction. */
internal fun ConversationController.updateCachedIndexSnapshotAfterCommit(
    snapshot: WindowApplySnapshot,
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
    fastExtend: Boolean,
    evictedIds: List<String>,
) {
    if (fastExtend && commitPlan.departedIds.isEmpty() && evictedIds.isEmpty()) {
        advanceCachedIndexSnapshot(
            baseSnapshot = prepared.compactedIndexSnapshot ?: snapshot.indexSnapshot,
            updatedRecords = updatedRecordsForFastCommit(prepared, commitPlan),
            updatedOrder = prepared.changedAuthoritativeOrder,
        )
    } else {
        cachedWindowIndexSnapshot = null
    }
}

/** Collects newly updated records from [prepared] for O(delta) index-snapshot advancement. */
internal fun ConversationController.updatedRecordsForFastCommit(
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
): Map<String, TimelineMessageRecordFfi> =
    if (commitPlan.projectIds.isEmpty()) {
        emptyMap()
    } else {
        buildMap(commitPlan.projectIds.size) {
            prepared.rowsNeedingProjection.forEach { row ->
                val id = row.record.messageIdHex
                if (id in commitPlan.projectIds) {
                    timelineRecords[id]?.let { put(id, it) }
                }
            }
        }
    }

/**
 * Replaces already-published rows in place after Markdown hydration via structural sharing,
 * or returns false to fall back whenever row membership or authoritative ordering changed.
 */
internal fun ConversationController.tryPublishHydratedRowsInPlace(
    updatedRowIds: Set<String>,
    previousItemCount: Int,
    previousRecordCount: Int,
): Boolean {
    val currentTimeline = timeline as? UniqueTimelineList
    val membershipUnchanged =
        currentTimeline != null &&
            updatedRowIds.isNotEmpty() &&
            hasSteadyAuthoritativeTailState() &&
            timelineItemsById.size == previousItemCount &&
            timelineRecords.size == previousRecordCount &&
            currentTimeline.size == timelineItemsById.size &&
            appState.hiddenMessageIdsInGroup(conversationAccountRef, group.groupIdHex).isEmpty()
    val nextTimeline =
        if (membershipUnchanged) {
            updatedRowIds
                .associateWith { id -> timelineItemsById["msg:$id"] }
                .takeIf { map -> map.values.all { it != null } }
                ?.let { byId -> replaceHydratedRowsPersistently(currentTimeline, byId) }
        } else {
            null
        }
    if (nextTimeline == null) return false
    publishTimelineSnapshot(
        nextTimeline = nextTimeline,
        mayContainHiddenRows = timelineItemsById.maybeHiddenRowCount > 0,
        mayHaveRetentionExpiries = false,
        anchorKeys = publishedTimelineAnchorKeys,
        publishMode = TimelinePublishMode.HYDRATED_IN_PLACE,
    )
    return true
}

/** Replaces matching rows in [currentTimeline] scanning from the tail and sharing unchanged chunks. */
private fun replaceHydratedRowsPersistently(
    currentTimeline: UniqueTimelineList,
    byId: Map<String, TimelineMessage?>,
): UniqueTimelineList? {
    var updated = currentTimeline
    var matched = 0
    var valid = true
    var index = updated.lastIndex
    while (index >= 0 && matched < byId.size && valid) {
        val existing = updated[index]
        val replacement = byId[existing.record.messageIdHex]
        if (replacement != null) {
            valid =
                existing.authoritativeOrder == replacement.authoritativeOrder &&
                existing.presentationId == replacement.presentationId
            updated = updated.withReplaced(index, replacement)
            matched += 1
        }
        index -= 1
    }
    return updated.takeIf { valid && matched == byId.size }
}
