package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi

/** One optimistic preview plus the acceptance order it must retain through reconciliation. */
internal data class OptimisticChatListPreviewEntry(
    val preview: ChatListMessagePreviewFfi,
    val activitySequence: ULong,
    val confirmedMessageIdHex: String? = null,
    val pendingAuthoritativeRow: ChatListRowFfi? = null,
)

/** Mutable per-row reconciliation state; its baseline remains authoritative engine data. */
internal data class OptimisticChatListPreviewState(
    var baselineRow: ChatListRowFfi,
    var baselineActivitySequence: ULong,
    val entries: LinkedHashMap<String, OptimisticChatListPreviewEntry> = linkedMapOf(),
    val reservedActivitySequenceById: LinkedHashMap<String, ULong> = linkedMapOf(),
    var failedFallbackEntry: OptimisticChatListPreviewEntry? = null,
    val confirmedActivitySequenceById: LinkedHashMap<String, ULong> = linkedMapOf(),
    val baselineActivitySequenceByLastMessage: LinkedHashMap<ChatListLastMessageActivity, ULong> = linkedMapOf(),
) {
    /** Deep-copies mutable maps so controller handoff never aliases the outgoing owner. */
    internal fun snapshot(): OptimisticChatListPreviewState =
        copy(
            entries = LinkedHashMap(entries),
            reservedActivitySequenceById = LinkedHashMap(reservedActivitySequenceById),
            confirmedActivitySequenceById = LinkedHashMap(confirmedActivitySequenceById),
            baselineActivitySequenceByLastMessage = LinkedHashMap(baselineActivitySequenceByLastMessage),
        )

    /** A newer accepted send has a truthful pending state even while its Markdown document is unavailable. */
    internal fun awaitingSendPreview(): Boolean =
        (reservedActivitySequenceById.values.maxOrNull() ?: 0uL) >
            maxOf(
                baselineActivitySequence,
                entries.values.maxOfOrNull { it.activitySequence } ?: 0uL,
                failedFallbackEntry?.activitySequence ?: 0uL,
            )

    internal fun hasOptimisticSendPreview(): Boolean {
        val preparedPreviewExists = entries.isNotEmpty() || failedFallbackEntry != null
        return awaitingSendPreview() || preparedPreviewExists
    }

    /** Parks an echo until publish settles, preserving the newer row when the waiting echo is stale. */
    internal fun parkWaitingEcho(
        row: ChatListRowFfi,
        match: OptimisticChatListPreviewMatch,
    ): ChatListRowFfi? {
        val entryKey = match.entryKey
        val entry = entryKey?.let(entries::get)
        return when {
            entryKey == null || entry == null || entry.confirmedMessageIdHex != null -> null
            entry.preview.deliveryState == ChatListMessageDeliveryStateFfi.FAILED -> null
            match.activitySequence < baselineActivitySequence -> baselineRow
            else -> {
                baselineRow = row.keepingLastMessageOf(baselineRow)
                entries[entryKey] = entry.copy(pendingAuthoritativeRow = row)
                row
            }
        }
    }

    /** Returns true only after reservations, pending entries, failures, and confirmations are drained. */
    internal fun hasNoOptimisticPreviewWork(): Boolean =
        entries.isEmpty() &&
            reservedActivitySequenceById.isEmpty() &&
            failedFallbackEntry == null &&
            confirmedActivitySequenceById.isEmpty()
}

/** Same-process, account-bound state transferred during a live chat-controller replacement. */
internal data class OptimisticChatListPreviewHandoff(
    val accountRef: String,
    val rowsByGroup: Map<String, ChatListRowFfi>,
    val activitySequenceByGroup: Map<String, ULong>,
    val statesByGroup: Map<String, OptimisticChatListPreviewState>,
    val nextActivitySequence: ULong,
)

/** Stable activity identity used to preserve sequence tie-breakers across repeated projections. */
internal data class ChatListLastMessageActivity(
    val activitySortAt: ULong,
    val timelineAt: ULong?,
    val messageIdHex: String?,
)

/** Restores a previous preview only while the optimistic message still owns it. */
internal fun rollbackOptimisticChatListPreview(
    current: ChatListRowFfi,
    previous: ChatListRowFfi,
    optimisticMessageIdHex: String,
): ChatListRowFfi =
    if (current.lastMessage?.messageIdHex == optimisticMessageIdHex) {
        previous
    } else {
        current
    }

/** This row's own fields with the last message and sort position of [baseline]. */
internal fun ChatListRowFfi.keepingLastMessageOf(baseline: ChatListRowFfi): ChatListRowFfi =
    copy(lastMessage = baseline.lastMessage, activitySortAt = baseline.activitySortAt)
