package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.TimelineMessage

/**
 * Returns the transcript-visible rows of [timeline], reusing [timeline] directly in O(1) when the
 * controller's index proves no edit or agent rows are present.
 */
internal fun visibleConversationTimeline(
    timeline: List<TimelineMessage>,
    mayContainHiddenRows: Boolean,
): List<TimelineMessage> =
    if (!mayContainHiddenRows) {
        timeline
    } else {
        timeline.filter(::conversationTimelineRowVisible)
    }

/** Zero-copy [List] view of [TimelineMessage.presentationId] for the reading scroll indicator. */
internal fun timelinePresentationKeyView(rows: List<TimelineMessage>): List<String> =
    if (rows.isEmpty()) {
        emptyList()
    } else {
        object : AbstractList<String>(), RandomAccess {
            override val size: Int get() = rows.size

            /** Returns the presentation id for the row at [index]. */
            override fun get(index: Int): String = rows[index].presentationId
        }
    }

/** Zero-copy [List] view of `(presentationId, messageIdHex)` anchor keys for viewport structure checks. */
internal fun timelineAnchorKeyView(rows: List<TimelineMessage>): List<Pair<String, String>> =
    if (rows.isEmpty()) {
        emptyList()
    } else {
        object : AbstractList<Pair<String, String>>(), RandomAccess {
            override val size: Int get() = rows.size

            /** Returns the `(presentationId, messageIdHex)` anchor key pair for the row at [index]. */
            override fun get(index: Int): Pair<String, String> {
                val row = rows[index]
                return row.presentationId to row.record.messageIdHex
            }
        }
    }

/** Returns positive retention expiry timestamps in [rows], or empty in O(1) when no row carries a deadline. */
internal fun timelineRetentionExpiries(
    rows: List<TimelineMessage>,
    mayHaveExpiries: Boolean,
): List<ULong> =
    if (!mayHaveExpiries) {
        emptyList()
    } else {
        rows.mapNotNull { it.record.retentionExpiresAt?.takeIf { expiry -> expiry > 0uL } }
    }
