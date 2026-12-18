package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi

/**
 * Total fallback order for rows that do not have an MDK authoritative ordinal:
 * engine timestamp, then local arrival order, then message id.
 *
 * Written as an explicit chain rather than `compareValuesBy`. That helper
 * takes its selectors as `vararg (T) -> Comparable<*>?`, so each call
 * allocates a `Function1[3]` and boxes both `ULong` keys through
 * `ULong.box-impl` to satisfy the `Comparable` return type. This runs once
 * per comparison of an O(n log n) sort that re-runs on every timeline
 * publish. `ULong.compareTo` compares the underlying longs directly.
 */
internal fun compareTimelineMessages(
    left: TimelineMessage,
    right: TimelineMessage,
): Int {
    val byRecordedAt = left.record.recordedAt.compareTo(right.record.recordedAt)
    if (byRecordedAt != 0) return byRecordedAt
    val byTimelineOrder = left.timelineOrder.compareTo(right.timelineOrder)
    return if (byTimelineOrder != 0) byTimelineOrder else left.id.compareTo(right.id)
}

private val AUTHORITATIVE_TIMELINE_COMPARATOR =
    Comparator<TimelineMessage> { left, right ->
        val leftOrder = left.authoritativeOrder ?: ULong.MAX_VALUE
        val rightOrder = right.authoritativeOrder ?: ULong.MAX_VALUE
        val byOrder = leftOrder.compareTo(rightOrder)
        if (byOrder != 0) byOrder else left.id.compareTo(right.id)
    }

/**
 * Preserves MDK's relative order for authoritative rows while merging local
 * overlays at their timestamp position. Local rows include optimistic sends,
 * unresolved local projections, and transient position bridges.
 */
internal fun orderTimelineMessagesForDisplay(messages: List<TimelineMessage>): List<TimelineMessage> {
    if (messages.size <= 1) return messages.toList()
    val seenIds = HashSet<String>(messages.size * 2)
    val ordered = ArrayList<TimelineMessage>(messages.size)
    var overlays: ArrayList<TimelineMessage>? = null
    for (message in messages) {
        if (!seenIds.add(message.id)) continue
        if (message.authoritativeOrder != null) {
            ordered.add(message)
        } else {
            val list = overlays ?: ArrayList<TimelineMessage>().also { overlays = it }
            list.add(message)
        }
    }
    if (ordered.size > 1) {
        ordered.sortWith(AUTHORITATIVE_TIMELINE_COMPARATOR)
    }
    val pendingOverlays = overlays
    return if (pendingOverlays == null) {
        ordered
    } else {
        if (pendingOverlays.size > 1) {
            pendingOverlays.sortWith(::compareTimelineMessages)
        }
        if (ordered.isEmpty()) {
            pendingOverlays
        } else {
            for (overlay in pendingOverlays) {
                insertTimelineOverlayByFallbackOrder(ordered, overlay)
            }
            ordered
        }
    }
}

/** Whether a projection should retain its MDK page position in the display order. */
internal fun TimelineMessageRecordFfi.usesAuthoritativePageOrder(): Boolean =
    invalidationStatus == null ||
        sourceEpoch != null ||
        sourceMessageIdHex != null

/** Inserts an unanchored overlay without disturbing authoritative relative order. */
private fun insertTimelineOverlayByFallbackOrder(
    rows: MutableList<TimelineMessage>,
    overlay: TimelineMessage,
) {
    if (overlay.projected?.usesAuthoritativePageOrder() != false) {
        val precedingIndex = rows.indexOfLast { row -> compareTimelineMessages(row, overlay) <= 0 }
        rows.add(precedingIndex + 1, overlay)
        return
    }
    // A terminal row can fall inside an authoritative timestamp inversion.
    // Once the authoritative prefix reaches the same or a later timestamp, a
    // lower timestamp cannot reopen a safe gap or the stale row could become
    // the live head again. Previously inserted overlays remain stable.
    var authoritativePrefixMaximumAt: ULong? = null
    var insertionIndex = 0
    for ((index, row) in rows.withIndex()) {
        if (row.authoritativeOrder != null) {
            authoritativePrefixMaximumAt =
                maxOf(authoritativePrefixMaximumAt ?: row.record.recordedAt, row.record.recordedAt)
            if (authoritativePrefixMaximumAt >= overlay.record.recordedAt) break
        }
        insertionIndex = index + 1
    }
    rows.add(insertionIndex, overlay)
}
