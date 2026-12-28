package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.notifications.AgentFailureRegistry
import dev.ipf.whitenoise.android.notifications.PushWakeDiagnostics
import dev.ipf.whitenoise.android.notifications.PushWakeEvent

private const val MILLIS_PER_SECOND = 1_000uL

/** Whether this row is an agent's turn, the item that spans one whole run. */
private fun TimelineMessageRecordFfi.isAgentTurn(): Boolean = agentItem?.itemType == "turn"

/** Whether this row is a turn whose latest version ended in a failure MDK lets alert. */
private fun TimelineMessageRecordFfi.isFailedTurn(): Boolean =
    isAgentTurn() &&
        agentItem?.state == AgentItemStateFfi.FAILED &&
        agentItem?.alerts == true &&
        !deleted &&
        invalidationStatus == null

/**
 * Decides an agent turn's update from its stored row, or returns null when [messageIdHex] is not a turn and the read
 * state governs it as usual. A failed turn alerts even when the read marker of the chat's [row] already covers it,
 * because MDK updates the turn in place where the run began, above messages that came later. In a group only the
 * member whose request started the turn is alerted; a turn that names no request alerts everyone. A turn that no
 * longer counts as failed, such as one that a retry finished, is withheld. Rows outside [page] are read one at a time
 * through [olderRow], whose failures propagate.
 */
internal suspend fun agentTurnState(
    update: NotificationUpdateFfi,
    messageIdHex: String,
    page: List<TimelineMessageRecordFfi>,
    row: ChatListRowFfi?,
    refreshPage: (suspend () -> List<TimelineMessageRecordFfi>)? = null,
    olderRow: suspend (String) -> TimelineMessageRecordFfi?,
): NotificationCandidateState? {
    /** The stored row [id], from the page when it holds it. */
    suspend fun find(id: String) = page.firstOrNull { it.messageIdHex.equals(id, ignoreCase = true) } ?: olderRow(id)

    /** Whether [turn] ran for this update's account. */
    suspend fun isMine(turn: TimelineMessageRecordFfi): Boolean {
        val request = turn.agentItem?.startedByMessageIdHex?.takeIf(String::isNotBlank)
        return update.isDm || request == null || find(request)?.sender.equals(update.accountIdHex, ignoreCase = true)
    }

    val turn = find(messageIdHex)?.takeIf { it.isAgentTurn() }
    return when {
        turn == null -> null
        turn.isFailedTurn() && isMine(turn) -> {
            val head = row?.lastMessage
            val effectivePage =
                if (head != null && refreshPage != null && needsHeadRefresh(head, turn, page)) {
                    runCatchingCancellable { refreshPage() }.getOrElse { page }
                } else {
                    page
                }
            val newest = head?.takeIf { isHeadNewerThanTurn(it, turn, effectivePage) }
            NotificationCandidateState.AgentFailure(row?.lastReadMessageIdHex, newest?.messageIdHex)
        }
        else -> NotificationCandidateState.Removed
    }
}

/** Whether [head] is missing from [page] so a fresh timeline read can establish authoritative epoch order. */
private fun needsHeadRefresh(
    head: ChatListMessagePreviewFfi,
    turn: TimelineMessageRecordFfi,
    page: List<TimelineMessageRecordFfi>,
): Boolean =
    head.messageIdHex.isNotBlank() &&
        !head.messageIdHex.equals(turn.messageIdHex, ignoreCase = true) &&
        page.none { it.messageIdHex.equals(head.messageIdHex, ignoreCase = true) }

/** Whether [head] sits after [turn] in [page]'s authoritative timeline order, falling back to timestamp off-page. */
private fun isHeadNewerThanTurn(
    head: ChatListMessagePreviewFfi,
    turn: TimelineMessageRecordFfi,
    page: List<TimelineMessageRecordFfi>,
): Boolean {
    if (head.messageIdHex.isBlank() || head.messageIdHex.equals(turn.messageIdHex, ignoreCase = true)) return false
    val headIndex = page.indexOfFirst { it.messageIdHex.equals(head.messageIdHex, ignoreCase = true) }
    val turnIndex = page.indexOfFirst { it.messageIdHex.equals(turn.messageIdHex, ignoreCase = true) }
    return when {
        headIndex >= 0 && turnIndex >= 0 -> headIndex > turnIndex
        headIndex >= 0 -> true
        else -> head.timelineAt >= turn.timelineAt
    }
}

/**
 * Posts a verified failure once per turn, as a fixed sentence in place of the agent's own text: that text can carry
 * provider details, which stay in the chat. The caller must not enrich the card, since that would resolve the text
 * again. A write that did not happen gives the claim back, so a later delivery can still alert.
 */
internal suspend fun WhiteNoiseAppState.postAgentFailure(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
    failure: NotificationCandidateState.AgentFailure,
    redactForUpgrade: Boolean = false,
): Boolean {
    val messageIdHex = update.messageIdHex.orEmpty()
    val receipt = AgentFailureRegistry.Receipt(failure.readMarker, failure.newestMessageIdHex)
    if (!AgentFailureRegistry.claim(update.accountRef, update.groupIdHex, messageIdHex, receipt)) {
        PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
        return true
    }
    var written = false
    try {
        if (redactForUpgrade) {
            written =
                showRedactedNotificationUpdate(update, firstPost, silent = true, allowFallbackAlert = false) {
                    noteNotificationWritten(update, receivedAtElapsedMs)
                }
            PushWakeDiagnostics.event(if (written) PushWakeEvent.Posted else PushWakeEvent.Suppressed)
        } else {
            val preview = appContext.getString(R.string.agent_run_failed)
            val content =
                firstPost.content?.copy(previewText = preview, reactedToPreview = null, mediaKind = ReplyMediaKind.None)
            writeInitialNotification(
                update = update.copy(previewText = preview, reactedToPreview = null, sticker = null),
                firstPost = firstPost.copy(content = content),
                receivedAtElapsedMs = receivedAtElapsedMs,
                onWritten = { written = true },
            )
        }
    } finally {
        if (!written) AgentFailureRegistry.release(update.accountRef, update.groupIdHex, messageIdHex)
    }
    return written
}

/** The agent turns among a card's [entryIds], keyed by lowercase id, reading rows outside [page] by id. */
internal suspend fun agentTurnRows(
    entryIds: List<String>,
    page: List<TimelineMessageRecordFfi>,
    olderRow: suspend (String) -> TimelineMessageRecordFfi?,
): Map<String, TimelineMessageRecordFfi> {
    val rows = page.associateBy { it.messageIdHex.lowercase() }
    return entryIds
        .mapTo(LinkedHashSet()) { it.lowercase() }
        .mapNotNull { id -> (rows[id] ?: olderRow(id))?.takeIf { it.isAgentTurn() }?.let { id to it } }
        .toMap()
}

/**
 * Whether a card's entry for a failed turn may stay, or null when [messageIdHex] is not a turn. The turn's row keeps
 * its old place in the chat, so being behind the read marker does not make the failure read. It stays until the
 * marker moves after the alert, or the turn is hidden, removed or no longer failed. An entry [shownDuringRead] of
 * [state] is newer than the marker in it, and stays for the next pass. After a restart there is no receipt, so an
 * entry shown before the chat's last read message leaves and any other is remembered again.
 */
internal fun isAgentFailureEntryShowable(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
    shownAtMs: Long,
    shownDuringRead: Boolean,
    state: NotificationReconciliationState,
): Boolean? {
    val turn = state.agentTurns[messageIdHex.lowercase()] ?: return null
    if (!turn.isFailedTurn() || messageIdHex.lowercase() in state.hidden) return false
    val marker = state.row?.lastReadMessageIdHex
    val receipt = AgentFailureRegistry.receipt(accountRef, groupIdHex, messageIdHex)
    if (receipt != null) return shownDuringRead || receipt.readMarker.equals(marker, ignoreCase = true)
    val lastReadAtMs = (state.row?.lastReadTimelineAt ?: 0uL) * MILLIS_PER_SECOND
    val unseen = lastReadAtMs <= shownAtMs.coerceAtLeast(0L).toULong()
    if (unseen) AgentFailureRegistry.claim(accountRef, groupIdHex, messageIdHex, AgentFailureRegistry.Receipt(marker))
    return unseen
}
