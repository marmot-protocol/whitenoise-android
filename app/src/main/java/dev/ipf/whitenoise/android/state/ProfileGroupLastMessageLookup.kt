@file:Suppress("TooManyFunctions") // Cohesive profile last-message lookup, departure guard, and timeline matching.

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.agent.isAgentOwnThreadMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How many rows one lookup page asks MDK for. */
private const val PROFILE_LAST_MESSAGE_PAGE_SIZE: UInt = 50u

/**
 * How many pages one lookup may read. Four pages bound a profile open to 200 native rows, the
 * same budget global search gives one batch. When the budget runs out with history still below the
 * last page, the lookup reports [ProfileGroupLastMessageResult.Unavailable] rather than claiming
 * the member never posted.
 */
private const val PROFILE_LAST_MESSAGE_MAX_PAGES: Int = 4

/** MDK's attachment-type filter with no narrowing, so text and every attachment class stay eligible. */
private const val MDK_ATTACHMENT_ANY: UInt = 0u

/** Milliseconds in one second, for turning a row's disappearing deadline into a wall-clock instant. */
private const val MILLIS_PER_SECOND = 1_000L

/**
 * The latest locally stored message a group member sent, or why the sheet cannot show one (#4892).
 * [Exhausted] means the stored history holds no eligible message for this member; the sheet must
 * not turn that into "this person never posted", because other devices or removed history may hold
 * messages this account never received. [Unavailable] means the lookup could not answer within its
 * bound, so the sheet offers at most a retry.
 */
internal sealed interface ProfileGroupLastMessageResult {
    /** The newest eligible row, with the short preview the profile row can render. */
    data class Found(
        val messageIdHex: String,
        val timelineAt: ULong,
        val preview: String?,
        /** Unix millis when the message's disappearing deadline passes, or null when it never does. */
        val expiresAtMillis: Long?,
    ) : ProfileGroupLastMessageResult

    /** The bounded history read reached the start of the account's stored messages and found none. */
    data object Exhausted : ProfileGroupLastMessageResult

    /** A native failure, a non-canonical member id, or the page budget ended before history did. */
    data object Unavailable : ProfileGroupLastMessageResult
}

/**
 * Reads the newest eligible message the group member in [context] sent (#4892), newest first, from
 * the account that owns the group. One profile open costs at most [PROFILE_LAST_MESSAGE_MAX_PAGES]
 * searches, each narrowed natively to that group and sender; opening or scrolling the roster reads
 * nothing per member.
 *
 * A row is eligible when it is user-authored conversation text or an attachment-only message, is not
 * deleted, invalidated on a losing branch, past its disappearing deadline or hidden on this device.
 * Edits, reactions, deletes and membership events therefore never answer the row.
 *
 * A blocked member's history stays stored but is never answered, and neither is a group this account has left, whether
 * the block or departure landed before or during the read.
 */
internal suspend fun WhiteNoiseAppState.findLatestGroupMemberMessage(
    context: ProfileGroupContext,
    nowMillis: Long = System.currentTimeMillis(),
): ProfileGroupLastMessageResult {
    // MDK can only narrow one exact account id. An id it cannot filter would force the host to page
    // through the whole group to find this sender, which is exactly the unbounded read this lookup
    // refuses; report that it cannot answer instead of implying the member has no messages.
    val sender = nativeSenderFilter(setOf(context.memberIdHex)) ?: return ProfileGroupLastMessageResult.Unavailable
    withheldLastMessageAnswer(context)?.let { return it }
    return try {
        val hiddenIds =
            withContext(Dispatchers.IO) {
                hiddenMessageIdsInGroupOrNull(context.accountRef, context.groupIdHex)
            }
        if (hiddenIds == null) {
            ProfileGroupLastMessageResult.Unavailable
        } else {
            val result = readShowableGroupMemberMessage(context, sender, hiddenIds, nowMillis)
            withheldLastMessageAnswer(context) ?: result
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        ProfileGroupLastMessageResult.Unavailable
    }
}

/**
 * The newest message of [senderIdHex] that is not being removed here. A delete or hide admitted while the search ran
 * excludes its message and searches once more; a second one leaves the answer unavailable.
 */
private suspend fun WhiteNoiseAppState.readShowableGroupMemberMessage(
    context: ProfileGroupContext,
    senderIdHex: String,
    hiddenIds: Set<String>,
    nowMillis: Long,
): ProfileGroupLastMessageResult {
    /** One bounded search that skips [excluded]. */
    suspend fun search(excluded: Set<String>) =
        readLatestGroupMemberMessage(context.groupIdHex, senderIdHex, excluded, nowMillis) { query ->
            messageSearchNativeGate.read {
                // No traced overload here: #4892 asks for no extra telemetry beyond the read itself.
                marmotIo { timelineMessages(context.accountRef, query) }
            }
        }

    /** What a pending or stored delete or hide covers at this moment. */
    fun removed() =
        conversationControllers
            .newestMatching(context.accountRef, context.groupIdHex)
            ?.messageIdsBeingRemoved()
            .orEmpty() + cachedHiddenMessageIdsInGroup(context.accountRef, context.groupIdHex)

    /** Whether this answer names a message that is now being removed. */
    fun ProfileGroupLastMessageResult.isRemoved(): Boolean =
        this is ProfileGroupLastMessageResult.Found &&
            messageIdHex in removed()

    val excluded = hiddenIds + removed()
    val first = search(excluded)
    val answer = if (first.isRemoved()) search(excluded + removed()) else first
    return if (answer.isRemoved()) ProfileGroupLastMessageResult.Unavailable else answer
}

/** Messages a delete or hide in this conversation is removing, before MDK or the hidden-message store says so. */
private fun ConversationController.messageIdsBeingRemoved(): Set<String> =
    deletedMessageIds + pendingTimelineRemovedMessageIds + batchDeletePresentation.pendingLocalHideIds.value

/**
 * What the row answers in place of a message while this member's messages may not be shown, or null when they may.
 * A blocked member and a group this account has left have nothing available here. An unknown block list cannot prove
 * that the member is not blocked, so it offers a retry.
 */
private fun WhiteNoiseAppState.withheldLastMessageAnswer(context: ProfileGroupContext): ProfileGroupLastMessageResult? =
    if (hasLeftProfileGroup(context)) {
        ProfileGroupLastMessageResult.Exhausted
    } else {
        when (runtimeMirrors.blocks.automaticHoldFor(context.accountRef, context.memberIdHex)) {
            null -> null
            AutomaticAttachmentHold.BlockedSender -> ProfileGroupLastMessageResult.Exhausted
            else -> ProfileGroupLastMessageResult.Unavailable
        }
    }

/** Whether the open conversation behind [context] says this account is no longer a member of its group. */
internal fun WhiteNoiseAppState.hasLeftProfileGroup(context: ProfileGroupContext): Boolean =
    conversationControllers.newestMatching(context.accountRef, context.groupIdHex)?.let { controller ->
        controller.selfMembership.selfLeft ||
            controller.group.selfMembership.isNonMember() ||
            (controller.membersVerified && !controller.isSelfMember)
    } == true

/**
 * The answer of [findLatestGroupMemberMessage] taken from the messages the open conversation has already loaded, or
 * null when they cannot prove it. It reads nothing from MDK or the hidden-message store: visibility is what that
 * conversation last published, so it is safe during composition. The same eligibility rules apply, and it also
 * withholds messages being deleted or hidden here, people who are or may be blocked, and chats this account has left.
 * The window must hold the newest messages of this account's conversation in the current runtime.
 */
internal fun WhiteNoiseAppState.loadedLatestGroupMemberMessage(
    context: ProfileGroupContext,
    nowMillis: Long = System.currentTimeMillis(),
): ProfileGroupLastMessageResult.Found? =
    nativeSenderFilter(setOf(context.memberIdHex))
        ?.takeIf { withheldLastMessageAnswer(context) == null }
        ?.let { sender ->
            val controller =
                conversationControllers
                    .newestMatching(context.accountRef, context.groupIdHex)
                    ?.takeIf { it.holdsNewestMessagesFor(this) }
            val visible = controller?.resolvedVisibleMessageIds()
            visible?.let {
                controller.timelineRecords.values
                    .filter {
                        it.messageIdHex in visible && it.isEligibleGroupMemberMessage(sender, emptySet(), nowMillis)
                    }.maxWithOrNull(compareBy({ it.timelineAt }, { it.messageIdHex }))
                    ?.toFoundResult()
            }
        }

/**
 * The messages this conversation shows right now, or null when it last published without a readable hide list. It
 * uses only what is already in memory.
 */
private fun ConversationController.resolvedVisibleMessageIds(): Set<String>? {
    val key = MessageHidePreferences.preferenceKey(conversationAccountRef, group.groupIdHex)
    if (key != null && key in appState.hiddenMessageStoreRecovery().withheldTimelines.value) return null
    val hidden = appState.cachedHiddenMessageIdsInGroup(conversationAccountRef, group.groupIdHex)
    val removed = messageIdsBeingRemoved() + hidden
    return timeline.mapNotNullTo(HashSet()) { row -> row.record.messageIdHex.takeIf { it !in removed } }
}

/** Whether this conversation still speaks for [appState]'s runtime and its loaded messages reach the newest one. */
private fun ConversationController.holdsNewestMessagesFor(appState: WhiteNoiseAppState): Boolean =
    conversationRuntimeGeneration == appState.runtimeGeneration &&
        hasPublishedAuthoritativeTimeline &&
        !hasMoreAfter &&
        isSelfMember

/**
 * The bounded read behind [findLatestGroupMemberMessage], with the native page read injected so the
 * cursor, filters and eligibility rules are directly testable. [senderIdHex] is already canonical and
 * [hiddenIds] is already scoped to this account and group. A native failure answers
 * [ProfileGroupLastMessageResult.Unavailable], never an exhausted history.
 */
internal suspend fun readLatestGroupMemberMessage(
    groupIdHex: String,
    senderIdHex: String,
    hiddenIds: Set<String>,
    nowMillis: Long,
    readPage: suspend (TimelineMessageQueryFfi) -> TimelinePageFfi,
): ProfileGroupLastMessageResult =
    try {
        scanNewestEligible(groupIdHex, senderIdHex, hiddenIds, nowMillis, readPage)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        // A native failure is an unavailable answer, not an exhausted history.
        ProfileGroupLastMessageResult.Unavailable
    }

/**
 * Walks the page budget asking for the newest page first. MDK returns each page oldest first, so the
 * last eligible row is the newest one on the page and the first row is the oldest. That first row
 * becomes the cursor for the next, older page, so a page whose rows are all ineligible (an edit, a
 * reaction, an expired message) moves the scan instead of re-reading the same rows; MDK's cursor is a
 * row identity (time, message id, group), and preserving all three keeps the next page strictly older.
 *
 * A page's newest eligible row answers immediately. Only the end of the stored history answers
 * [ProfileGroupLastMessageResult.Exhausted]; a page that reports more history but offers no row to
 * continue from, or a scan that spends the whole budget, answers [ProfileGroupLastMessageResult.Unavailable].
 */
private suspend fun scanNewestEligible(
    groupIdHex: String,
    senderIdHex: String,
    hiddenIds: Set<String>,
    nowMillis: Long,
    readPage: suspend (TimelineMessageQueryFfi) -> TimelinePageFfi,
): ProfileGroupLastMessageResult {
    var cursor: Triple<ULong, String, String>? = null
    var answer: ProfileGroupLastMessageResult = ProfileGroupLastMessageResult.Unavailable
    var pagesRead = 0
    while (pagesRead < PROFILE_LAST_MESSAGE_MAX_PAGES) {
        pagesRead++
        val page = readPage(profilePageQuery(groupIdHex, senderIdHex, cursor))
        val newest = page.messages.lastOrNull { it.isEligibleGroupMemberMessage(senderIdHex, hiddenIds, nowMillis) }
        if (newest != null) return newest.toFoundResult()
        // MDK reports more history but returned no row to continue from. Do not guess that the
        // history ended, because that guess is what would turn into "never posted".
        val oldest = page.messages.firstOrNull()
        if (!page.hasMoreBefore || oldest == null) {
            answer =
                if (page.hasMoreBefore) {
                    ProfileGroupLastMessageResult.Unavailable
                } else {
                    ProfileGroupLastMessageResult.Exhausted
                }
            break
        }
        cursor = Triple(oldest.timelineAt, oldest.messageIdHex, oldest.groupIdHex)
    }
    return answer
}

/** One page of stored history, narrowed natively to [senderIdHex] and continuing below [cursor]. */
private fun profilePageQuery(
    groupIdHex: String,
    senderIdHex: String,
    cursor: Triple<ULong, String, String>?,
): TimelineMessageQueryFfi =
    TimelineMessageQueryFfi.searchPage(
        groupIdHex = groupIdHex,
        search = null,
        sender = senderIdHex,
        since = null,
        until = null,
        attachmentType = MDK_ATTACHMENT_ANY,
        cursor = cursor,
        limit = PROFILE_LAST_MESSAGE_PAGE_SIZE,
    )

/** Whether this row may answer the profile row for [senderIdHex] right now. */
internal fun TimelineMessageRecordFfi.isEligibleGroupMemberMessage(
    senderIdHex: String,
    hiddenIds: Set<String>,
    nowMillis: Long,
): Boolean =
    sender.equals(senderIdHex, ignoreCase = true) &&
        invalidationStatus == null &&
        !isAgentOwnThreadMessage() &&
        isTimelineMessageVisible(messageIdHex, hiddenIds) &&
        !isRetentionExpiredForSearch(this, nowMillis) &&
        // No needle: this admits a body or an accepted attachment, and excludes edits, reactions,
        // deletes and membership events by kind.
        ChatListMessageSearch.isEligibleMatch(searchableTimelineRecord(this), ciNeedle = "")

/** The row identity the sheet needs to jump to the message, plus the one-line preview it shows. */
private fun TimelineMessageRecordFfi.toFoundResult(): ProfileGroupLastMessageResult.Found =
    ProfileGroupLastMessageResult.Found(
        messageIdHex = messageIdHex,
        timelineAt = timelineAt,
        preview = messageSearchSnippet(searchableTimelineRecord(this), needle = "")?.text,
        expiresAtMillis = retentionDeadlineMillis(this),
    )

/**
 * The row's disappearing deadline as unix millis, or null when it never expires. The sheet re-reads
 * when this instant passes so an open profile stops offering a message the transcript has hidden.
 */
private fun retentionDeadlineMillis(record: TimelineMessageRecordFfi): Long? {
    val seconds = retentionDeadlineForSearch(record)
    return if (seconds == null || seconds > Long.MAX_VALUE.toULong() / MILLIS_PER_SECOND.toULong()) {
        null
    } else {
        seconds.toLong() * MILLIS_PER_SECOND
    }
}
