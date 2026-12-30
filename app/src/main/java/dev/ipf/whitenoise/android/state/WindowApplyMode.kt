package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.nostrEventReferenceTokens
import dev.ipf.whitenoise.android.ui.markdownDocumentProfileReferenceBech32s
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * How one authoritative window replaces what the timeline is holding.
 *
 * MDK returns the whole bounded window on every command, not a delta, so the app decides what that
 * means for the rows already on screen.
 */
internal enum class WindowApplyMode {
    /**
     * The window is a new place in history with nothing in common with the rows held: open,
     * reconnect, a far jump, or a whole-window refresh. Every index is cleared first, so nothing
     * from the old position can survive into the new one.
     */
    REPLACE,

    /**
     * The window shares at least one row with what the timeline holds — it slid by a page, came
     * back to the live tail, or a new arrival grew it. Rows the window still holds keep their
     * projected items, rows it slid past are retained (see `ConversationTimelineRetention.kt`),
     * rows it proves gone depart, and the page's rows take ordinals aligned to a shared row, so
     * the reader's list only ever grows or changes the rows that actually changed.
     */
    EXTEND,
}

/** Whether this mode reconciles optimistic sends and admits delayed projections. */
internal val WindowApplyMode.reconcilesOptimistic: Boolean get() = this == WindowApplyMode.REPLACE

/** Immutable controller state needed to prepare one window without touching Compose state. */
internal data class WindowApplySnapshot(
    val heldRecords: List<TimelineMessageRecordFfi>,
    val pendingProjectionIds: Set<String>,
    val heldOrder: Map<String, ULong> = emptyMap(),
    val unprojectedRecordIds: Set<String> = emptySet(),
    val indexMutationRevision: Long? = null,
    val heldRecordsById: Map<String, TimelineMessageRecordFfi>? = null,
    val indexSnapshot: ImmutableWindowIndexSnapshot? = null,
)

/** Copies mutable record, bridge and ordinal indexes before suspending on the preparation dispatcher. */
internal fun currentWindowApplySnapshot(
    heldRecords: Collection<TimelineMessageRecordFfi>,
    pendingProjectionIds: Collection<String>,
    heldOrder: Map<String, ULong> = emptyMap(),
    unprojectedRecordIds: Set<String> = emptySet(),
    indexMutationRevision: Long? = null,
) = WindowApplySnapshot(
    heldRecords = heldRecords.toList(),
    pendingProjectionIds = pendingProjectionIds.toSet(),
    heldOrder = heldOrder.toMap(),
    unprojectedRecordIds = if (unprojectedRecordIds.isEmpty()) emptySet() else unprojectedRecordIds.toSet(),
    indexMutationRevision = indexMutationRevision,
)

/** The display index key of a projected row, `msg:<id>`. */
private fun preparedProjectedItemId(messageIdHex: String): String = "msg:$messageIdHex"

/** Pure result of interpreting a native window before the main-thread commit. */
internal data class PreparedWindowRow(
    val record: TimelineMessageRecordFfi,
    val actionRecord: AppMessageRecordFfi?,
    val projectedItemId: String,
    val needsProjection: Boolean,
    val reconcilesOptimistic: Boolean,
)

/** Cheap main-thread validation of a diff prepared while other projection writers could run. */
internal data class WindowApplyCommitPlan(
    val departedIds: Set<String>,
    val projectIds: Set<String>,
) {
    val touchedIds: Set<String> get() = departedIds + projectIds
}

/** Rechecks mutable indexes before committing an EXTEND prepared from an earlier snapshot. */
internal fun PreparedWindowApply.planCommit(
    snapshot: WindowApplySnapshot,
    liveRecords: Map<String, TimelineMessageRecordFfi>,
    projectedItemIds: Set<String>,
    pendingProjectionIds: Set<String>,
    liveIndexMutationRevision: Long? = null,
): WindowApplyCommitPlan {
    // Only rows the page proved gone depart (see `departedRetainedIds`), and only while a concurrent
    // writer has not already removed them; rows the window merely slid past are retained.
    val departedIds =
        if (this.departedIds.isEmpty()) emptySet() else this.departedIds.filterTo(HashSet()) { it in liveRecords }
    if (snapshot.indexMutationRevision != null && liveIndexMutationRevision == snapshot.indexMutationRevision) {
        val projectIds =
            if (mode == WindowApplyMode.EXTEND && pendingProjectionIds.isNotEmpty()) {
                projectedRowIds.filterTo(linkedSetOf()) { it !in pendingProjectionIds }
            } else {
                projectedRowIds
            }
        return WindowApplyCommitPlan(departedIds, projectIds)
    }
    val snapshotById =
        snapshotRecordsById ?: snapshot.heldRecords.associateBy(TimelineMessageRecordFfi::messageIdHex)
    val projectIds =
        buildSet {
            rows.forEach { row ->
                val id = row.record.messageIdHex
                // The exact send bridge must place deferred media at its final position.
                if (mode == WindowApplyMode.EXTEND && id in pendingProjectionIds) return@forEach
                if (
                    row.needsProjection ||
                    liveRecords[id] !== snapshotById[id] ||
                    row.projectedItemId !in projectedItemIds
                ) {
                    add(id)
                }
            }
        }
    return WindowApplyCommitPlan(departedIds, projectIds)
}

/** Pure result of interpreting a native window before the main-thread commit. */
internal data class PreparedWindowApply(
    val rows: List<PreparedWindowRow>,
    val mode: WindowApplyMode,
    val departedIds: Set<String>,
    val authoritativeOrder: Map<String, ULong>,
    val profileIds: Set<String>,
    val mentionBech32s: Set<String> = emptySet(),
    val eventReferenceTokens: Set<String> = emptySet(),
    val records: List<TimelineMessageRecordFfi> = rows.map(PreparedWindowRow::record),
    val rawMessageIds: List<String> = records.map(TimelineMessageRecordFfi::messageIdHex),
    val rowsNeedingProjection: List<PreparedWindowRow> = rows.filter(PreparedWindowRow::needsProjection),
    val projectedRowIds: Set<String> = rowsNeedingProjection.mapTo(linkedSetOf()) { it.record.messageIdHex },
    val changedAuthoritativeOrder: Map<String, ULong> = authoritativeOrder,
    val recordsNeedingMarkdownHydration: List<TimelineMessageRecordFfi> =
        records.filter(::needsTimelineMarkdownHydration),
    val snapshotRecordsById: Map<String, TimelineMessageRecordFfi>? = null,
    val hasNewInboundRecord: Boolean = false,
    val preparedFrameDelta: PreparedWindowFrameDelta? = null,
    val compactedIndexSnapshot: ImmutableWindowIndexSnapshot? = null,
    val keepsRowsBefore: Boolean = false,
)

/** Deterministic work counters plus separately measured preparation and main-commit durations. */
data class WindowApplyPerformanceSample(
    val preparedRowCount: Int,
    val committedProjectionCount: Int,
    val preparationNanos: Long,
    val mainCommitNanos: Long,
)

internal data class TimedPreparedWindowApply(
    val value: PreparedWindowApply,
    val durationNanos: Long,
)

/** Couples the off-main preparation duration with the measured main-thread commit cost. */
internal fun TimedPreparedWindowApply.performanceSample(
    prepared: PreparedWindowApply,
    committedProjectionCount: Int,
    commitStartedAtNanos: Long,
    commitFinishedAtNanos: Long,
    snapshotDurationNanos: Long = 0L,
) = WindowApplyPerformanceSample(
    preparedRowCount = prepared.rows.size,
    committedProjectionCount = committedProjectionCount,
    preparationNanos = durationNanos,
    mainCommitNanos = ((commitFinishedAtNanos - commitStartedAtNanos) + snapshotDurationNanos).coerceAtLeast(0L),
)

/** Runs pure row preparation on the injected dispatcher and times only that work. */
@Suppress("LongParameterList") // Pure off-main window preparation inputs.
internal suspend fun prepareWindowApplyOn(
    dispatcher: CoroutineDispatcher,
    nanoTime: () -> Long,
    page: TimelinePageFfi,
    snapshot: WindowApplySnapshot,
    replaceWindow: Boolean,
    reconcileNewExtendedRecords: Boolean,
    previousFrame: ConversationWindowFrame? = null,
    nextFrame: ConversationWindowFrame? = null,
): TimedPreparedWindowApply =
    withContext(dispatcher) {
        val startedAt = nanoTime()
        val prepared =
            tracedPagingSection(ConversationPagingTraceSection.PREPARE) {
                prepareWindowApply(
                    page = page,
                    snapshot = snapshot,
                    replaceWindow = replaceWindow,
                    reconcileNewExtendedRecords = reconcileNewExtendedRecords,
                    previousFrame = previousFrame,
                    nextFrame = nextFrame,
                )
            }
        TimedPreparedWindowApply(
            value = prepared,
            durationNanos = (nanoTime() - startedAt).coerceAtLeast(0L),
        )
    }

/**
 * Derives the immutable part of a window application.
 *
 * Callers may run this on a background dispatcher: it only reads [snapshot] and [page], and returns
 * fresh collections for the main-thread commit to consume.
 */
@Suppress("LongParameterList") // Pure off-main window preparation inputs.
internal fun prepareWindowApply(
    page: TimelinePageFfi,
    snapshot: WindowApplySnapshot,
    replaceWindow: Boolean,
    reconcileNewExtendedRecords: Boolean = false,
    previousFrame: ConversationWindowFrame? = null,
    nextFrame: ConversationWindowFrame? = null,
): PreparedWindowApply {
    val compacted = snapshot.indexSnapshot?.takeIf { it.needsCompaction }?.compact()
    val heldBefore =
        compacted?.recordsById
            ?: snapshot.heldRecordsById
            ?: snapshot.heldRecords.associateBy(TimelineMessageRecordFfi::messageIdHex)
    val heldOrder = compacted?.orderById ?: snapshot.heldOrder
    val orderShift = if (replaceWindow) null else windowOrderShift(page, heldOrder)
    // A window that shares no ordered row with the held ones is a new place in history, whatever
    // the caller asked for; one that does extends the held rows and keeps the ones it dropped.
    val mode = if (orderShift == null) WindowApplyMode.REPLACE else WindowApplyMode.EXTEND
    val authoritativeOrder = WindowApplyPreparationSupport.buildAuthoritativeOrder(page, orderShift)
    val changedAuthoritativeOrder =
        if (mode == WindowApplyMode.REPLACE) {
            authoritativeOrder
        } else {
            authoritativeOrder.filter { (id, ordinal) -> heldOrder[id] != ordinal }
        }
    val departedIds =
        if (mode == WindowApplyMode.EXTEND) {
            departedRetainedIds(page, heldOrder, authoritativeOrder, snapshot.pendingProjectionIds)
        } else {
            replacedRowsGone(page, heldOrder, snapshot.pendingProjectionIds)
        }
    val carriedTokens =
        if (mode == WindowApplyMode.EXTEND) {
            heldBefore.markdownTokensFor(page.messages.mapTo(linkedSetOf()) { it.messageIdHex })
        } else {
            emptyMap()
        }
    val rows =
        WindowApplyPreparationSupport.prepareWindowRows(
            page,
            snapshot,
            heldBefore,
            carriedTokens,
            mode,
            reconcileNewExtendedRecords,
        )
    val rowsNeedingProjection = rows.filter(PreparedWindowRow::needsProjection)
    val identityRows = if (mode == WindowApplyMode.EXTEND) rowsNeedingProjection else rows
    val records = rows.map(PreparedWindowRow::record)
    return PreparedWindowApply(
        rows = rows,
        mode = mode,
        departedIds = departedIds,
        authoritativeOrder = authoritativeOrder,
        profileIds = WindowApplyPreparationSupport.collectProfileIds(identityRows),
        mentionBech32s = WindowApplyPreparationSupport.collectMentionBech32s(identityRows),
        eventReferenceTokens = WindowApplyPreparationSupport.collectEventReferenceTokens(identityRows),
        records = records,
        rowsNeedingProjection = rowsNeedingProjection,
        projectedRowIds = rowsNeedingProjection.mapTo(linkedSetOf()) { it.record.messageIdHex },
        changedAuthoritativeOrder = changedAuthoritativeOrder,
        recordsNeedingMarkdownHydration = records.filter(::needsTimelineMarkdownHydration),
        snapshotRecordsById = heldBefore,
        hasNewInboundRecord = WindowApplyPreparationSupport.hasNewInboundRecord(rowsNeedingProjection, heldBefore),
        preparedFrameDelta = nextFrame?.let { prepareWindowFrameDelta(previous = previousFrame, next = it) },
        compactedIndexSnapshot = compacted,
        keepsRowsBefore = mode == WindowApplyMode.EXTEND && keepsRowsBefore(page, heldOrder, authoritativeOrder),
    )
}

/** Pure off-main preparation helpers kept grouped so [prepareWindowApply] stays concise. */
private object WindowApplyPreparationSupport {
    /** Computes aligned or replacement-based authoritative ordinals for one page. */
    fun buildAuthoritativeOrder(
        page: TimelinePageFfi,
        orderShift: Long?,
    ): Map<String, ULong> =
        buildMap(page.messages.size) {
            page.messages.forEachIndexed { index, record ->
                if (record.usesAuthoritativePageOrder()) {
                    put(record.messageIdHex, shiftedOrder(index, orderShift))
                }
            }
        }

    /** Builds prepared rows with carried Markdown tokens and per-row projection flags. */
    @Suppress("LongParameterList") // Pure off-main window preparation inputs.
    fun prepareWindowRows(
        page: TimelinePageFfi,
        snapshot: WindowApplySnapshot,
        heldBefore: Map<String, TimelineMessageRecordFfi>,
        carriedTokens: Map<String, MarkdownDocumentFfi>,
        mode: WindowApplyMode,
        reconcileNewExtendedRecords: Boolean,
    ): List<PreparedWindowRow> =
        page.messages.map { record ->
            val carried = record.withCarriedMarkdownTokens(carriedTokens, heldBefore)
            val current = heldBefore[record.messageIdHex]
            val needsProjection =
                mode == WindowApplyMode.REPLACE ||
                    current == null ||
                    record.messageIdHex in snapshot.unprojectedRecordIds ||
                    !timelineRecordsRenderEqual(current, carried)
            PreparedWindowRow(
                record = carried,
                actionRecord = if (needsProjection) TimelineProjector.toAppMessageRecord(carried) else null,
                projectedItemId = preparedProjectedItemId(record.messageIdHex),
                needsProjection = needsProjection,
                reconcilesOptimistic =
                    mode.reconcilesOptimistic ||
                        (reconcileNewExtendedRecords && record.messageIdHex !in heldBefore),
            )
        }

    /** Collects sender, reply-sender, and reactor profile ids for the rows needing identity warm. */
    fun collectProfileIds(rows: List<PreparedWindowRow>): Set<String> =
        buildSet {
            rows.forEach { row ->
                add(row.record.sender)
                row.record.replyPreview?.let { add(it.sender) }
                row.record.reactions.userReactions
                    .forEach { add(it.sender) }
            }
        }

    /** Collects Markdown profile-reference bech32 identifiers for the rows needing identity warm. */
    fun collectMentionBech32s(rows: List<PreparedWindowRow>): Set<String> =
        rows.flatMapTo(linkedSetOf()) { markdownDocumentProfileReferenceBech32s(it.record.contentTokens) }

    /** Collects Markdown Nostr event reference tokens for the rows needing decoder pre-warm. */
    fun collectEventReferenceTokens(rows: List<PreparedWindowRow>): Set<String> =
        rows.flatMapTo(linkedSetOf()) { nostrEventReferenceTokens(it.record.contentTokens) }

    /** True when any newly arriving non-control row in [rows] was sent by another participant. */
    fun hasNewInboundRecord(
        rows: List<PreparedWindowRow>,
        heldBefore: Map<String, TimelineMessageRecordFfi>,
    ): Boolean =
        rows.any { row ->
            val rec = row.record
            rec.direction != "sent" &&
                rec.messageIdHex !in heldBefore &&
                !dev.ipf.whitenoise.android.core.MessageProjector
                    .isControlMutationKind(rec.kind)
        }
}

/** A page that holds [messageId] again retires its pending removal, without copying the set for every other row. */
internal fun ConversationController.retirePendingTimelineRemoval(messageId: String) {
    if (messageId in pendingTimelineRemovedMessageIds) {
        pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds - messageId
    }
}

/**
 * Re-stamps the display order of rows this page kept.
 *
 * A row whose bubble would render identically skips re-projection, which is what makes an extended
 * window cheap — but its projected item still carries the ordinal from where the window used to sit.
 * Display sorts on that ordinal, so without this the kept rows would be ordered by a stale window
 * and a page would visibly scramble history. Rows carrying a local position override keep it, since
 * an in-flight send owns its own placement until MDK confirms it.
 */
internal fun ConversationController.refreshAuthoritativeOrder(page: TimelinePageFfi) {
    page.messages.forEach { record ->
        val id = record.messageIdHex
        val itemId = "msg:$id"
        val item = timelineItemsById[itemId] ?: return@forEach
        val ordinal =
            authoritativeTimelineOrderByMessageId[id]
                ?.takeUnless { id in localTimelineOrderOverrides || id in localTimelineTimestampOverrides }
        if (item.authoritativeOrder != ordinal) {
            timelineItemsById[itemId] = item.copy(authoritativeOrder = ordinal)
        }
    }
}

/**
 * How far the page's ordinals must move to line up with the rows the timeline already holds, or
 * null when the page must be applied as a replacement: it shares no ordered row, the shared rows
 * disagree on the shift (a row was inserted or removed inside the span, so the rows after it
 * moved), or a new row at an edge would land on an ordinal a row outside the page still holds.
 * Any of those would stamp page rows over retained rows, so the retained ordinals are only trusted
 * when every shared row sits exactly where the shift puts it.
 */
internal fun windowOrderShift(
    page: TimelinePageFfi,
    heldOrder: Map<String, ULong>,
): Long? {
    val indexed = page.messages.withIndex()
    val shared = indexed.filter { (_, record) -> record.messageIdHex in heldOrder }
    val shift =
        shared.firstOrNull()?.let { (index, record) -> heldOrder.getValue(record.messageIdHex).toLong() - index }
            ?: return null
    val aligned = shared.all { (index, record) -> heldOrder.getValue(record.messageIdHex).toLong() - index == shift }
    val pageIds = page.messages.mapTo(HashSet(page.messages.size)) { it.messageIdHex }
    val retainedOrdinals = heldOrder.entries.filter { it.key !in pageIds }.mapTo(HashSet()) { it.value.toLong() }
    val collides =
        indexed.any { (index, record) -> record.messageIdHex !in heldOrder && index + shift in retainedOrdinals }
    return shift.takeIf { aligned && !collides }
}

/** A page row's ordinal: aligned to the held rows when extending, counted from the base when replacing. */
internal fun shiftedOrder(
    index: Int,
    shift: Long?,
): ULong =
    if (shift == null) {
        AUTHORITATIVE_ORDER_BASE + index.toULong()
    } else {
        (index.toLong() + shift).coerceAtLeast(0L).toULong()
    }

/**
 * Held rows that a replacing page proves gone: a held row between two rows that the page still carries, as its window
 * has no gaps. Shared rows in another order prove nothing, because then a row was moved.
 */
internal fun replacedRowsGone(
    page: TimelinePageFfi,
    heldOrder: Map<String, ULong>,
    pendingProjectionIds: Set<String>,
): Set<String> {
    val shared = page.messages.mapNotNull { heldOrder[it.messageIdHex] }
    if (shared.size < 2 || shared.zipWithNext().any { (before, after) -> before >= after }) return emptySet()
    val pageIds = page.messages.mapTo(HashSet(page.messages.size)) { it.messageIdHex }
    return heldOrder
        .filter { (id, ordinal) ->
            id !in pageIds && id !in pendingProjectionIds && ordinal in shared.first()..shared.last()
        }.keys
}
