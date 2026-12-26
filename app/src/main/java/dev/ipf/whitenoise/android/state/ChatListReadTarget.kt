package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatConversationKindFfi.GROUP
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.NOT_APPLICABLE
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.THREAD_MESSAGE_KIND
import kotlinx.coroutines.withTimeoutOrNull

/** The result of a complete lookup, including history with no accepted message. */
internal data class ChatListReadTarget(
    val messageId: String?,
)

/**
 * Selects an accepted read target for the explicit chat-list command. Native unpublished sends sort after
 * accepted history, so moving the durable marker to one would also swallow future accepted messages.
 */
internal suspend fun ChatsController.nativeLastMessageIdForRead(
    item: ChatListItem,
    owner: ChatListActionOwner,
    fromAuthoritativeRow: Boolean,
): ChatListReadTarget? {
    val group = item.group.groupIdHex
    val optimistic = optimisticChatListPreviewByGroup[chatRowKey(group)].takeUnless { fromAuthoritativeRow }
    val baseline = (optimistic?.baselineRow ?: item.projection)?.lastMessage
    val newestEntry =
        optimistic?.let { state ->
            state.entries.values
                .filter { entry ->
                    entry.activitySequence > state.baselineActivitySequence &&
                        (entry.confirmedMessageIdHex != null || entry.pendingAuthoritativeRow?.lastMessage != null)
                }.maxByOrNull { it.activitySequence }
        }
    val newest = newestEntry?.pendingAuthoritativeRow?.lastMessage ?: baseline
    val knownAcceptedId = newest.acceptedIncomingId() ?: baseline.acceptedIncomingId()
    // The optimistic commit can be a locally stored send, and a peer receipt can make an unpublished
    // native row look delivered. Verify timeline ordering whenever an outgoing row could be the tail.
    if (newestEntry?.confirmedMessageIdHex == null && (newest == null || newest.acceptedIncomingId() != null)) {
        return ChatListReadTarget(knownAcceptedId)
    }
    val includeGroupActivity = item.projection?.conversationKind == GROUP
    return runCatchingCancellable {
        withTimeoutOrNull(CHAT_LIST_BATCH_STEP_TIMEOUT_MS) {
            findAcceptedReadTarget(owner, group, knownAcceptedId, includeGroupActivity)
        }
    }.getOrNull()
}

/** A native chat-list preview already made the eligibility decision for a received or system row. */
private fun ChatListMessagePreviewFfi?.acceptedIncomingId(): String? =
    this?.takeIf { it.deliveryState == NOT_APPLICABLE }?.messageIdHex?.takeIf(String::isNotBlank)

/** Walk the native page order, using the oldest row as the exclusive cursor into the next page. */
private suspend fun ChatsController.findAcceptedReadTarget(
    owner: ChatListActionOwner,
    group: String,
    knownAcceptedId: String?,
    includeGroupActivity: Boolean,
): ChatListReadTarget? {
    var before: TimelineMessageRecordFfi? = null
    do {
        val page =
            appState.marmotIo(MarmotTraceSection.TIMELINE_READ) {
                if (!chatListActionIsCurrent(owner)) return@marmotIo null
                timelineMessages(
                    owner.accountRef,
                    TimelineMessageQueryFfi.page(
                        groupIdHex = group,
                        search = null,
                        before = before?.timelineAt,
                        beforeMessageId = before?.messageIdHex,
                        after = null,
                        afterMessageId = null,
                        limit = ConversationTimelinePageLimit,
                    ),
                )
            } ?: break
        val target =
            page.messages.lastOrNull { row ->
                row.invalidationStatus == null &&
                    row.hasCanonicalReadOrder() &&
                    (row.messageIdHex == knownAcceptedId || row.isChatListReadActivity(includeGroupActivity))
            }
        if (target != null || !page.hasMoreBefore) {
            return ChatListReadTarget(target?.messageIdHex ?: knownAcceptedId)
        }
        before =
            page.messages
                .firstOrNull()
                ?.takeUnless { it.messageIdHex == before?.messageIdHex }
    } while (before != null && chatListActionIsCurrent(owner))
    return null
}

/** A source ID or epoch keeps this row inside native accepted timeline order. */
private fun TimelineMessageRecordFfi.hasCanonicalReadOrder(): Boolean =
    messageIdHex.isNotBlank() &&
        (sourceMessageIdHex != null || sourceEpoch != null)

/** Mirrors MDK chat_list_activity_filter_sql for the accepted timeline rows a read marker can use. */
private fun TimelineMessageRecordFfi.isChatListReadActivity(includeGroupActivity: Boolean): Boolean =
    kind == MARMOT_CHAT_EVENT_KIND ||
        kind == MessageProjector.KindPoll ||
        (kind == THREAD_MESSAGE_KIND && replyToMessageIdHex != null) ||
        (
            includeGroupActivity &&
                MessageProjector.isGroupSystemKind(kind) &&
                tags.singleOrNull()?.values?.let(groupActivityTags::contains) == true
        )

private val groupActivityTags =
    setOf("member_added", "member_removed", "member_left", "admin_added", "admin_removed")
        .mapTo(hashSetOf()) { listOf("system", it) }
