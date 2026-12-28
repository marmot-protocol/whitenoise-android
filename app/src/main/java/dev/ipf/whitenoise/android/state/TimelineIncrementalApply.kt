package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi

/**
 * Main-thread fast paths for steady-state `EXTEND` window commits.
 *
 * When no concurrent writer mutated the controller's timeline indexes while off-main preparation
 * ran, the commit touches only the rows and ordinals that actually changed instead of rescanning
 * every retained row on the main thread.
 */
internal fun ConversationController.canUseFastExtendCommit(
    snapshot: WindowApplySnapshot,
    prepared: PreparedWindowApply,
): Boolean =
    prepared.mode == WindowApplyMode.EXTEND &&
        snapshot.indexMutationRevision == timelineIndexRevision.value &&
        pendingProjectionsAwaitingBridge.isEmpty() &&
        snapshot.pendingProjectionIds.isEmpty() &&
        localTimelineOrderOverrides.isEmpty() &&
        localTimelineTimestampOverrides.isEmpty()

/**
 * Projects the prepared rows that [commitPlan] selected and clears any pending removal or local
 * delete markers. On a clean EXTEND with no pending removals or local deletes, iterates only the
 * rows needing projection instead of every retained row.
 */
internal fun ConversationController.applyPreparedWindowRows(
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
    fastExtend: Boolean,
    reconcileNewExtendedRecords: Boolean,
) {
    if (fastExtend && pendingTimelineRemovedMessageIds.isEmpty() && deletedMessageIds.isEmpty()) {
        prepared.rowsNeedingProjection.forEach { row ->
            val record = row.record
            val reconcilesOptimistic =
                row.reconcilesOptimistic || (reconcileNewExtendedRecords && record.messageIdHex !in timelineRecords)
            upsertProjectedRecord(
                record,
                reconcileOptimistic = reconcilesOptimistic,
                allowDelayedProjection = reconcilesOptimistic,
                preparedAction = row.actionRecord,
            )
        }
        return
    }
    prepared.rows.forEach { row ->
        val record = row.record
        retirePendingTimelineRemoval(record.messageIdHex)
        val reconcilesOptimistic =
            row.reconcilesOptimistic || (reconcileNewExtendedRecords && record.messageIdHex !in timelineRecords)
        if (record.messageIdHex in commitPlan.projectIds) {
            upsertProjectedRecord(
                record,
                reconcileOptimistic = reconcilesOptimistic,
                allowDelayedProjection = reconcilesOptimistic,
                preparedAction = row.actionRecord,
            )
        }
        if (record.deleted) {
            optimisticDeleteTombstones = optimisticDeleteTombstones - record.messageIdHex
        }
    }
}

/**
 * Refreshes cached display ordinals on kept items after an EXTEND window installs ordinals.
 *
 * On a clean EXTEND, only rows whose authoritative ordinal changed and were not just projected can
 * carry a stale ordinal; a steady-state tail arrival touches zero kept items.
 */
internal fun ConversationController.refreshAuthoritativeOrderForPrepared(
    applied: TimelinePageFfi,
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
    fastExtend: Boolean,
) {
    if (prepared.mode != WindowApplyMode.EXTEND) return
    if (!fastExtend) {
        refreshAuthoritativeOrder(applied)
        return
    }
    prepared.changedAuthoritativeOrder.forEach { (id, ordinal) ->
        if (id in commitPlan.projectIds) return@forEach
        val itemId = "msg:$id"
        val item = timelineItemsById[itemId] ?: return@forEach
        if (item.authoritativeOrder != ordinal) {
            timelineItemsById[itemId] = item.copy(authoritativeOrder = ordinal)
        }
    }
}

/**
 * Captures the pre-commit preconditions for an O(delta) tail-append publication.
 *
 * Returns the previous retained record count when every row in [commitPlan] is a brand-new tail
 * arrival strictly ordered after the currently published tail, or null to fall back to a full
 * index publish.
 */
internal fun ConversationController.captureTailAppendEligibility(
    prepared: PreparedWindowApply,
    commitPlan: WindowApplyCommitPlan,
    fastExtend: Boolean,
): Int? {
    val eligible =
        fastExtend &&
            publishedTimelineMatchesIndexRevision &&
            commitPlan.departedIds.isEmpty() &&
            commitPlan.projectIds.isNotEmpty() &&
            hasSteadyAuthoritativeTailState()
    val tailOrder = if (eligible) timeline.lastOrNull()?.authoritativeOrder else null
    val allStrictlyAfterTail =
        tailOrder != null &&
            prepared.rowsNeedingProjection.all { row ->
                val id = row.record.messageIdHex
                id !in timelineRecords && (prepared.authoritativeOrder[id]?.let { it > tailOrder } == true)
            }
    return timelineRecords.size.takeIf { allStrictlyAfterTail }
}

/**
 * Publishes strictly newer tail arrivals by appending them to the already-sorted [timeline] list
 * instead of rescanning, deduplicating, and sorting every retained row.
 *
 * Returns false whenever any invariant (retention eviction, hidden message, local expiry deadline,
 * non-authoritative row, or optimistic overlay) requires a full [publishTimelineFromIndexes] pass.
 */
internal fun ConversationController.tryPublishTailAppend(
    appendedRowIds: Set<String>,
    previousRecordCount: Int?,
): Boolean {
    val currentTimeline = timeline as? UniqueTimelineList
    val appendedItems =
        currentTimeline?.let { resolveTailAppendItems(appendedRowIds, previousRecordCount) }
            ?: return false
    val nextTimeline = currentTimeline.appendAll(appendedItems)
    val nextAnchorKeys =
        publishedTimelineAnchorKeys.appendAll(
            appendedItems.map { it.presentationId to it.record.messageIdHex },
        )
    publishTimelineSnapshot(
        nextTimeline = nextTimeline,
        mayContainHiddenRows = timelineItemsById.maybeHiddenRowCount > 0,
        mayHaveRetentionExpiries = false,
        mayContainAgentItems = timelineItemsById.agentItemCount > 0,
        mayContainAgentSettlements = timelineItemsById.agentSettlementRowCount > 0,
        mayContainEmojiSources = timelineItemsById.emojiSourceCandidateCount > 0,
        anchorKeys = nextAnchorKeys,
        publishMode = TimelinePublishMode.TAIL_APPEND,
    )
    if (loggedTimelineOrderingInversionPairs.isNotEmpty()) {
        loggedTimelineOrderingInversionPairs = emptySet()
    }
    if (appendedItems.any { it.projected?.edit != null }) {
        editsByTarget = aggregateTimelineEdits()
    }
    return true
}

/** Publication-coupled O(1) scan guards updated atomically before [ConversationController.timeline] publishes. */
internal data class PublishedTimelineScanFlags(
    val publishedTimeline: List<TimelineMessage>?,
    val mayContainHiddenRows: Boolean,
    val mayHaveRetentionExpiries: Boolean,
    val mayContainAgentItems: Boolean,
    val mayContainAgentSettlements: Boolean,
    val mayContainEmojiSources: Boolean,
    val appliedLocalHideIds: Set<String> = emptySet(),
) {
    companion object {
        /** Conservative flags for construction seeds before the first authoritative publication. */
        fun fromSeed(
            initialTimeline: List<TimelineMessage>,
            hasSeed: Boolean,
        ): PublishedTimelineScanFlags =
            PublishedTimelineScanFlags(
                publishedTimeline = initialTimeline,
                mayContainHiddenRows = hasSeed,
                mayHaveRetentionExpiries = hasSeed,
                mayContainAgentItems = hasSeed,
                mayContainAgentSettlements = hasSeed,
                mayContainEmojiSources = hasSeed,
            )
    }
}

/**
 * Publishes [nextTimeline] together with its detached anchor keys and publication-coupled scan guards. A null
 * [appliedLocalHideIds] means the hidden set could not be read: no hide counts as applied, so cached ones stay masked.
 */
@Suppress("LongParameterList")
internal fun ConversationController.publishTimelineSnapshot(
    nextTimeline: List<TimelineMessage>,
    mayContainHiddenRows: Boolean,
    mayHaveRetentionExpiries: Boolean,
    mayContainAgentItems: Boolean = timelineItemsById.agentItemCount > 0,
    mayContainAgentSettlements: Boolean = timelineItemsById.agentSettlementRowCount > 0,
    mayContainEmojiSources: Boolean =
        timelineItemsById.emojiSourceCandidateCount > 0 ||
            optimisticMessages.isNotEmpty() ||
            optimisticEdits.isNotEmpty(),
    anchorKeys: PersistentTimelineList<Pair<String, String>>? = null,
    publishMode: TimelinePublishMode = TimelinePublishMode.FULL,
    appliedLocalHideIds: Set<String>? = emptySet(),
) {
    appState.noteTimelineWithheld(conversationAccountRef, group.groupIdHex, withheld = appliedLocalHideIds == null)
    val published = UniqueTimelineList.from(nextTimeline)
    publishedTimelineScanFlags =
        PublishedTimelineScanFlags(
            publishedTimeline = published,
            mayContainHiddenRows = mayContainHiddenRows,
            mayHaveRetentionExpiries = mayHaveRetentionExpiries,
            mayContainAgentItems = mayContainAgentItems,
            mayContainAgentSettlements = mayContainAgentSettlements,
            mayContainEmojiSources = mayContainEmojiSources,
            appliedLocalHideIds = appliedLocalHideIds.orEmpty(),
        )
    publishedTimelineAnchorKeys =
        anchorKeys
            ?: PersistentTimelineList.from(published.map { it.presentationId to it.record.messageIdHex })
    val noOptimisticOverlays = optimisticMessages.isEmpty() && optimisticEdits.isEmpty()
    publishedTimelineIndexRevision =
        timelineIndexRevision.value.takeIf {
            noOptimisticOverlays &&
                timelineItemsById.nonAuthoritativeCount == 0 &&
                published.size == timelineItemsById.size
        }
    lastTimelinePublishMode = publishMode
    timeline = published
    // Structural equality in mutableStateOf may retain the prior reference when contents match; re-bind the identity.
    if (timeline !== published) {
        publishedTimelineScanFlags = publishedTimelineScanFlags.copy(publishedTimeline = timeline)
    }
}

/** Validates post-commit invariants and returns ordered new tail items, or null to fall back. */
private fun ConversationController.resolveTailAppendItems(
    appendedRowIds: Set<String>,
    previousRecordCount: Int?,
): List<TimelineMessage>? {
    val ready =
        previousRecordCount != null &&
            hasSteadyAuthoritativeTailState() &&
            timelineRecords.size == previousRecordCount + appendedRowIds.size &&
            appState.hiddenMessageIdsInGroupOrNull(conversationAccountRef, group.groupIdHex)?.isEmpty() == true
    val prevTailOrder = if (ready) timeline.lastOrNull()?.authoritativeOrder else null
    val appendedItems = prevTailOrder?.let { collectSortedTailItems(appendedRowIds, it) }
    return appendedItems?.takeIf { timeline.size + it.size == timelineOrder.size }
}

/** Checks that the controller holds a steady, overlay-free authoritative timeline ready for tail append. */
internal fun ConversationController.hasSteadyAuthoritativeTailState(): Boolean =
    !isHoldingInitialPageForEventCards &&
        hasPublishedAuthoritativeTimeline &&
        !initialTimelineSeedActive &&
        timelinePositionSettlementJob?.isActive != true &&
        publishSuppressionDepth == 0 &&
        optimisticMessages.isEmpty() &&
        optimisticEdits.isEmpty() &&
        optimisticSendPositionPreserves.isEmpty() &&
        localTimelineOrderOverrides.isEmpty() &&
        localTimelineTimestampOverrides.isEmpty() &&
        timelineItemsById.localExpiryDeadlineCount == 0 &&
        timelineItemsById.nonAuthoritativeCount == 0 &&
        timeline.isNotEmpty()

/** Resolves and orders the newly projected tail items strictly after [prevTailOrder], or null on mismatch. */
private fun ConversationController.collectSortedTailItems(
    appendedRowIds: Set<String>,
    prevTailOrder: ULong,
): List<TimelineMessage>? {
    val appendedItems = ArrayList<TimelineMessage>(appendedRowIds.size)
    var valid = true
    for (id in appendedRowIds) {
        val item = timelineItemsById["msg:$id"]
        val ordinal = item?.authoritativeOrder
        if (item == null || ordinal == null || ordinal <= prevTailOrder) {
            valid = false
            break
        }
        appendedItems.add(item)
    }
    if (!valid) return null
    if (appendedItems.size > 1) {
        appendedItems.sortWith(TAIL_ITEM_COMPARATOR)
    }
    return appendedItems
}

/** True when any retained or optimistic row carries a pinned local disappearing-message deadline. */
internal fun ConversationController.hasAnyLocalExpiryDeadline(): Boolean =
    timelineItemsById.localExpiryDeadlineCount > 0 || optimisticMessages.values.any(::hasLocalExpiryDeadline)

/** True when the currently published timeline may hold edit or agent rows that must be filtered before display. */
internal val ConversationController.timelineMayContainHiddenRows: Boolean
    get() {
        val flags = publishedTimelineScanFlags
        return flags.publishedTimeline !== timeline || flags.mayContainHiddenRows
    }

/** True when the currently published timeline may hold rows with positive retention expiries. */
internal val ConversationController.timelineMayHaveRetentionExpiries: Boolean
    get() {
        val flags = publishedTimelineScanFlags
        return flags.publishedTimeline !== timeline || flags.mayHaveRetentionExpiries
    }

/** True when the currently published timeline may hold projected agent items. */
internal val ConversationController.timelineMayContainAgentItems: Boolean
    get() {
        val flags = publishedTimelineScanFlags
        return flags.publishedTimeline !== timeline || flags.mayContainAgentItems
    }

/** True when the currently published timeline may hold projected agent settlement rows. */
internal val ConversationController.timelineMayContainAgentSettlements: Boolean
    get() {
        val flags = publishedTimelineScanFlags
        return flags.publishedTimeline !== timeline || flags.mayContainAgentSettlements
    }

/** True when the currently published timeline may hold rows that define received custom emoji artwork. */
internal val ConversationController.timelineMayContainEmojiSources: Boolean
    get() {
        val flags = publishedTimelineScanFlags
        return flags.publishedTimeline !== timeline || flags.mayContainEmojiSources
    }

/** True when `messageById` can skip its full retain scan because its keys already equal `timelineRecords.keys`. */
internal fun ConversationController.messageByIdAlreadyMatchesWindow(fastExtend: Boolean): Boolean =
    fastExtend &&
        optimisticMessages.isEmpty() &&
        messageById.size == timelineRecords.size

private val TAIL_ITEM_COMPARATOR =
    Comparator<TimelineMessage> { left, right ->
        val leftOrder = left.authoritativeOrder ?: ULong.MAX_VALUE
        val rightOrder = right.authoritativeOrder ?: ULong.MAX_VALUE
        val byOrder = leftOrder.compareTo(rightOrder)
        if (byOrder != 0) byOrder else left.id.compareTo(right.id)
    }
