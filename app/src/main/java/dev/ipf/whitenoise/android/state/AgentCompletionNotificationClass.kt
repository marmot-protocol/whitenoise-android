package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.notifications.AgentCompletionRegistry
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter

/** Rows in the first page read per sender: enough to find a message that just arrived and its tags. */
private const val COMPLETION_FIRST_PAGE_ROWS = 20u

/** Rows in each later page, read only while looking for a final answer's turn or its request. */
private const val COMPLETION_PAGE_ROWS = 200u

/** Pages read back per sender. A turn's row stays where the turn began, before its tool rows. */
private const val COMPLETION_PAGES = 3

/**
 * A sender's rows in [group], newest first, read page by page for at most [pages] pages. The first page is small, so
 * a remark is settled by one short read; each later page is one blocking read, made only when the rows before it did
 * not settle the question.
 */
internal fun senderRowsNewestFirst(
    group: String,
    sender: String,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
    pages: Int = COMPLETION_PAGES,
): Sequence<TimelineMessageRecordFfi> =
    sequence {
        var query =
            TimelineMessageQueryFfi
                .page(group, null, null, null, null, null, COMPLETION_FIRST_PAGE_ROWS)
                .copy(sender = sender)
        repeat(pages) {
            val page = read(query)
            yieldAll(page.messages.asReversed())
            val oldest = page.messages.firstOrNull()
            if (oldest == null || !page.hasMoreBefore || oldest.messageIdHex == query.beforeMessageId) return@sequence
            query =
                query.copy(
                    before = oldest.timelineAt,
                    beforeMessageId = oldest.messageIdHex,
                    limit = COMPLETION_PAGE_ROWS,
                )
        }
    }

/**
 * The turn an agent's chat message ends: its `turn` tag. A remark made while the agent works carries
 * `["phase", "commentary"]` and ends nothing, and neither does a deleted or invalidated message.
 *
 * Interim adapter: this reads the agent connector's raw tags on Android until MarmotKit reports which agent
 * messages should alert (marmot-protocol/marmot-agents#428, tracked in #5448). Remove it on adoption.
 */
internal fun TimelineMessageRecordFfi.finalAnswerTurn(): String? {
    val usable = agentItem == null && !deleted && invalidationStatus == null && !AgentItemReader.isCommentary(tags)
    return tags
        .map { it.values }
        .singleOrNull { it.firstOrNull() == "turn" }
        ?.getOrNull(1)
        ?.takeIf { usable && it.isNotBlank() }
}

/**
 * The request that started the turn the agent's message [answer] ends: the `started_by` message on the agent's turn
 * row, or null when [answer] is not a final answer or either row is not among the agent's newest rows. A turn row
 * that sorts before its answer, as one stored in the same second can, is kept while the answer is looked for.
 */
internal fun answeredRequest(
    group: String,
    agent: String,
    answer: String,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
): String? {
    // One pass, newest first: turn rows met before the answer are kept, later ones are read on demand.
    val rows = senderRowsNewestFirst(group, agent, read).iterator()
    val turnsBeforeAnswer = HashMap<String, TimelineMessageRecordFfi>()
    val turn =
        rows
            .asSequence()
            .onEach { row -> row.usableTurnId()?.let { turnsBeforeAnswer.putIfAbsent(it, row) } }
            .firstOrNull { it.messageIdHex.equals(answer, ignoreCase = true) }
            ?.finalAnswerTurn() ?: return null
    val turnRow = turnsBeforeAnswer[turn] ?: rows.asSequence().firstOrNull { it.usableTurnId() == turn }
    return turnRow?.agentItem?.startedByMessageIdHex?.takeIf(String::isNotBlank)
}

/** The turn ID of a usable turn row, or null for any other row. */
private fun TimelineMessageRecordFfi.usableTurnId(): String? = agentItem?.turn?.takeIf { isUsableAgentItem("turn") }

/** True when the agent's message [answer] ends a turn that a message [account] sent in [group] started. */
internal fun isCompletionFor(
    group: String,
    agent: String,
    account: String,
    answer: String,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
): Boolean {
    val request = answeredRequest(group, agent, answer, read) ?: return false
    return senderRowsNewestFirst(group, account, read).any { it.messageIdHex.equals(request, ignoreCase = true) }
}

/**
 * Whether [rememberAgentCompletion] reads this update: a known agent's plain message in a direct chat that does not
 * mention the receiving account. A mention keeps the Mentions channel, so it is never read.
 */
internal fun NotificationUpdateFfi.isCompletionCandidate(directConversation: Boolean): Boolean {
    val plainMessage =
        trigger == NotificationTriggerFfi.NEW_MESSAGE && !isFromSelf && !LocalNotificationFormatter.isReaction(this)
    val identified = !messageIdHex.isNullOrBlank() && accountIdHex.isNotBlank()
    return directConversation && plainMessage && identified && !isMention && AgentSenderRegistry.isAgent(this)
}

/**
 * Remembers an agent's message in a direct chat when it is the final answer to the receiving account's own request,
 * so it is posted on the Agent completions channel. Run after [rememberAgentSender]. A remark, another member's
 * request or a failed read leaves the message on Agent replies.
 */
internal suspend fun WhiteNoiseAppState.rememberAgentCompletion(
    update: NotificationUpdateFfi,
    directConversation: Boolean,
) {
    if (!update.isCompletionCandidate(directConversation)) return
    val message = update.messageIdHex.orEmpty().trim()
    val agent = update.sender.accountIdHex.trim()
    val account = update.accountIdHex.trim()
    val completion =
        runCatchingCancellable {
            marmotIo {
                isCompletionFor(update.groupIdHex, agent, account, message) { timelineMessages(update.accountRef, it) }
            }
        }.getOrNull() == true
    if (completion) AgentCompletionRegistry.remember(update.accountRef, update.groupIdHex, message)
}
