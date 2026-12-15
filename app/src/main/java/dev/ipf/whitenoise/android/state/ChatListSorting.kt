package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi

/**
 * Chat-list ordering: the comparator the visible list is sorted by, and the
 * per-row keys it reads.
 */

internal fun sortChatListItems(
    items: List<ChatListItem>,
    draftedAtSeconds: (ChatListItem) -> ULong? = { null },
): List<ChatListItem> {
    val size = items.size
    if (size <= 1) return items.toList()
    val draftedAt = LongArray(size) { NO_DRAFT_TIMESTAMP }
    var recencyTiesWithDraft: MutableSet<ChatListItemRecencyTie>? = null
    for (i in 0 until size) {
        val item = items[i]
        val draft = draftedAtSeconds(item)
        if (draft != null) {
            draftedAt[i] = draft.toLong()
            if (chatListItemRecencyComesFromDraft(item, draft)) {
                val ties = recencyTiesWithDraft ?: HashSet<ChatListItemRecencyTie>().also { recencyTiesWithDraft = it }
                ties.add(chatListItemRecencyTie(item, draft))
            }
        }
    }
    // Every key but the title is derived once per row rather than per
    // comparison. The recency key needs the draft timestamp, and the sequence
    // key needs a `ChatListItemRecencyTie` plus a set lookup to decide whether
    // arrival order still applies; computing those inside the comparator ran
    // them O(n log n) times and allocated a tie record on each one. The title
    // key stays lazy because it is memoized on the row and rows with distinct
    // recency never reach it.
    val entries =
        Array(size) { i ->
            val rawDraft = draftedAt[i]
            val draft = if (rawDraft == NO_DRAFT_TIMESTAMP) null else rawDraft.toULong()
            chatListSortEntry(items[i], draft, recencyTiesWithDraft)
        }
    entries.sortWith(CHAT_LIST_SORT_ENTRY_COMPARATOR)
    val sorted = ArrayList<ChatListItem>(size)
    for (entry in entries) {
        sorted.add(entry.item)
    }
    return sorted
}

private const val NO_DRAFT_TIMESTAMP = Long.MIN_VALUE

/**
 * One row's precomputed sort keys. Field order matches the comparator so the
 * two stay readable together; `pinnedPosition` carries the same
 * `Long.MAX_VALUE` sentinel an unpinned row sorted by before.
 */
private class ChatListSortEntry(
    val item: ChatListItem,
    val pinned: Boolean,
    val pinnedPosition: Long,
    val pendingConfirmation: Boolean,
    val recency: ULong,
    val sequence: ULong,
)

private fun chatListSortEntry(
    item: ChatListItem,
    draftedAt: ULong?,
    recencyTiesWithDraft: Set<ChatListItemRecencyTie>?,
): ChatListSortEntry {
    val pinned = item.pinned()
    val pinnedPosition = item.pinnedPosition()
    val pendingConfirmation = item.group.pendingConfirmation
    val recency = chatListItemDraftSortAt(item.latestAt, draftedAt)
    val tiedWithDraft =
        recencyTiesWithDraft != null &&
            ChatListItemRecencyTie(
                pendingConfirmation = pendingConfirmation,
                pinned = pinned,
                pinnedPosition = pinnedPosition,
                recency = recency,
            ) in recencyTiesWithDraft
    return ChatListSortEntry(
        item = item,
        pinned = pinned,
        pinnedPosition = pinnedPosition?.toLong() ?: Long.MAX_VALUE,
        pendingConfirmation = pendingConfirmation,
        recency = recency,
        // A draft-supplied or absent recency drops arrival order, so the whole
        // tie falls through to the stable title key instead of mixing
        // unrelated message sequences.
        sequence = if (recency == 0uL || tiedWithDraft) 0uL else item.activitySequence,
    )
}

/**
 * The pinned block first, in the engine's normalized manual order, then
 * pending confirmation, then draft-aware recency, then arrival order inside a
 * same-second tie, then the stable title key. Pins lead so an incoming invite
 * can never split the pinned section — invites head the unpinned rows, and a
 * pinned invite keeps its saved pin position. Comparisons are on primitives,
 * so nothing is boxed per comparison.
 */
private val CHAT_LIST_SORT_ENTRY_COMPARATOR =
    Comparator<ChatListSortEntry> { left, right ->
        val byPinned = right.pinned.compareTo(left.pinned)
        if (byPinned != 0) return@Comparator byPinned
        val byPinnedPosition = left.pinnedPosition.compareTo(right.pinnedPosition)
        if (byPinnedPosition != 0) return@Comparator byPinnedPosition
        val byPending = right.pendingConfirmation.compareTo(left.pendingConfirmation)
        if (byPending != 0) return@Comparator byPending
        val byRecency = right.recency.compareTo(left.recency)
        if (byRecency != 0) return@Comparator byRecency
        val bySequence = right.sequence.compareTo(left.sequence)
        if (bySequence != 0) {
            bySequence
        } else {
            chatListItemSortKey(left.item).compareTo(chatListItemSortKey(right.item))
        }
    }

// A chat with an unsent draft rises to reflect when drafting began, but only
// when that is newer than the chat's last activity — a stale draft never
// outranks a fresher incoming message. Same unix-seconds unit as [latestAt].
internal fun chatListItemDraftSortAt(
    latestAt: ULong?,
    draftedAt: ULong?,
): ULong = maxOf(latestAt ?: 0uL, draftedAt ?: 0uL)

private fun chatListItemRecencyComesFromDraft(
    item: ChatListItem,
    draftedAt: ULong?,
): Boolean = draftedAt != null && draftedAt > (item.latestAt ?: 0uL)

private data class ChatListItemRecencyTie(
    val pendingConfirmation: Boolean,
    val pinned: Boolean,
    val pinnedPosition: UInt?,
    val recency: ULong,
)

private fun chatListItemRecencyTie(
    item: ChatListItem,
    draftedAt: ULong?,
): ChatListItemRecencyTie =
    ChatListItemRecencyTie(
        pendingConfirmation = item.group.pendingConfirmation,
        pinned = item.pinned(),
        pinnedPosition = item.pinnedPosition(),
        recency = chatListItemDraftSortAt(item.latestAt, draftedAt),
    )

/**
 * Sort tie-breaker key. Mirrors the gating that the UI uses to derive a
 * display title: named groups sort by the *sanitized* projected/raw name
 * ([ChatListItem.sanitizedNamedTitle], the same value the row renders, so
 * hostile bidi/zero-width names can't make the order drift from the visible
 * titles); unnamed groups — including names that sanitization strips entirely —
 * sort by the peer account (stable; co-locates the same DM-shaped
 * conversation across renders) or, lacking that, the member count. The
 * raw group hex must never leak into the sort key — that's what the UI
 * stopped showing, and the sort would otherwise drift away from it.
 *
 * The value is memoized on the projection ([ChatListItem.sortTitleKey]) so a
 * tied comparison reuses it instead of re-sanitizing and re-lowercasing.
 */
internal fun chatListItemSortKey(item: ChatListItem): String = item.sortTitleKey

/** A selected draft, invitation, or empty row never inherits the previous message's deadline. */
internal fun ChatListItem.messagePreviewForRetention(): ChatListMessagePreviewFfi? =
    projection?.lastMessage?.takeIf {
        selectedPreview == null || selectedPreview == SelectedChatPreviewFfi.Message
    }

/** Uses only the selected message's pinned finite deadline; unknown, disabled, and overflow remain distinct. */
internal fun ChatListMessagePreviewFfi?.previewExpired(nowSeconds: ULong): Boolean =
    this != null &&
        retentionSeconds != null &&
        retentionSeconds != 0uL &&
        retentionExpiresAt?.let { nowSeconds >= it } == true
