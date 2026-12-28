package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardScope
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val NOTIFICATION_CANDIDATE_ATTEMPTS = 2
private const val NOTIFICATION_CANDIDATE_TIMEOUT_MILLIS = 1_500L

/**
 * The per-attempt read-state budget. Production always uses [NOTIFICATION_CANDIDATE_TIMEOUT_MILLIS]; a test that
 * proves the bound with a stalled binding shortens it instead of waiting out the real three seconds.
 */
@Volatile
@set:VisibleForTesting
internal var notificationCandidateTimeoutMillis: Long = NOTIFICATION_CANDIDATE_TIMEOUT_MILLIS

/** The latest timeline window a candidate is looked up in before the wider reconciliation page. */
private const val NOTIFICATION_CANDIDATE_PAGE_LIMIT = 30u

/** The read key's message slot for a group's pending-invite check, which no message id can collide with. */
private const val PENDING_INVITE_READ = "pending-invite"

/** What [NotificationCandidateGate] reads: MDK's durable state, this process's removals and its generations. */
internal interface NotificationCandidateGateHost {
    /** Advances when the notification post generation changes, so a read never outlives it. */
    val notificationPostEpoch: StalenessGuard

    /** Advances when the account cache is replaced, so a read never outlives it. */
    val profileCacheLifetime: StalenessGuard

    /** Whether this process recorded [messageIdHex] as removed from its conversation. */
    fun isContentRemoved(
        accountRef: String,
        groupIdHex: String,
        messageIdHex: String,
    ): Boolean

    /** The message ids this device hid in the conversation, a blocking read, or null when they cannot be read. */
    fun hiddenMessageIds(
        accountRef: String,
        groupIdHex: String,
    ): Collection<String>?

    /** MDK's chat-list row for the conversation, or null when it has none. */
    suspend fun chatListRow(
        accountRef: String,
        groupIdHex: String,
    ): ChatListRowFfi?

    /** Whether MDK's group record still awaits this account's acceptance, throwing when it cannot be read. */
    suspend fun groupPendingConfirmation(
        accountRef: String,
        groupIdHex: String,
    ): Boolean

    /** The conversation's latest timeline page of at most [limit] messages. */
    suspend fun timelinePage(
        accountRef: String,
        groupIdHex: String,
        limit: UInt,
    ): List<TimelineMessageRecordFfi>

    /** The conversation's stored row [messageIdHex] however old it is, or null when it has none. */
    suspend fun timelineRow(
        accountRef: String,
        groupIdHex: String,
        messageIdHex: String,
    ): TimelineMessageRecordFfi?
}

/**
 * Decides whether one notification candidate may still alert or be enriched, from MDK's durable read state (#2065,
 * #3323). It owns the bounded read coordinators for message candidates and for pending-invite checks, so an
 * abandoned invite read never holds the slot a message's read-state check needs.
 */
internal class NotificationCandidateGate(
    scope: CoroutineScope,
    private val host: NotificationCandidateGateHost,
) {
    private val candidateReads = NotificationCandidateReadCoordinator(scope, Dispatchers.IO)
    private val pendingInviteReads = NotificationCandidateReadCoordinator(scope, Dispatchers.IO)

    /** The first posts that could not be decided or written yet and are taken up again later. */
    val retries = NotificationCandidateRetries()

    /**
     * Reads MDK's durable state for one message candidate right before it may alert or be enriched (#2065, #3323).
     * Only incoming timeline messages are governed by the read state: reactions, invites and membership events
     * pass, except that nothing but the invitation itself rings for a group this account has not accepted, since
     * MDK still emits that group's messages and admin changes. A read, deleted or hidden candidate is withheld. A
     * read that fails or exceeds its bounded time is retried once, and a state that still cannot be read is
     * [NotificationCandidateState.Unknown]: the first write is withheld, because a stale alert is worse than a
     * late one, and [retries] reads it again, while enrichment of an already-posted card proceeds. An unread
     * message whose hide list alone stays unreadable is [NotificationCandidateState.UnreadHiddenListUnavailable],
     * which may alert only without its content (#5909). The outcome is logged without identifiers or content.
     */
    suspend fun state(
        update: NotificationUpdateFfi,
        phase: String,
    ): NotificationCandidateState {
        val messageIdHex = update.messageIdHex?.takeIf(String::isNotBlank)
        val governed =
            update.trigger == NotificationTriggerFfi.NEW_MESSAGE &&
                !update.isFromSelf &&
                !LocalNotificationFormatter.isReaction(update)
        if (!governed || messageIdHex == null) {
            val invitation = update.trigger == NotificationTriggerFfi.GROUP_INVITE
            return if (invitation) NotificationCandidateState.Unread else pendingInviteState(update)
        }
        val state =
            if (host.isContentRemoved(update.accountRef, update.groupIdHex, messageIdHex)) {
                NotificationCandidateState.Removed
            } else {
                readStateWithinBudget(update, messageIdHex)
            }
        appStateDebug { "notification candidate phase=$phase outcome=${state.logValue}" }
        return state
    }

    /** [state] for the first post, emitting its admission and read wait through opt-in WNPerf without identifiers. */
    suspend fun measuredPostState(update: NotificationUpdateFfi): NotificationCandidateState {
        val trace = PerformanceDiagnostics.begin(PerformanceOperation.NOTIFICATION_POST)
        val startedAt = SystemClock.elapsedRealtime()
        val state = state(update, "post")
        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        PerformanceDiagnostics.record(
            trace = trace,
            phase = PerformancePhase.NOTIFICATION_CANDIDATE_GATE,
            elapsedMs = elapsed,
            durationMs = elapsed,
            result =
                when (state) {
                    NotificationCandidateState.Unread,
                    is NotificationCandidateState.AgentFailure,
                    -> PerformanceResult.SUCCESS
                    NotificationCandidateState.Read,
                    NotificationCandidateState.Removed,
                    NotificationCandidateState.PendingInvite,
                    -> PerformanceResult.DROPPED
                    NotificationCandidateState.UnreadHiddenListUnavailable,
                    NotificationCandidateState.Unknown,
                    -> PerformanceResult.FAILURE
                },
            layer = PerformanceLayer.ANDROID,
        )
        return state
    }

    /**
     * Bounds each await to [notificationCandidateTimeoutMillis], at most [NOTIFICATION_CANDIDATE_ATTEMPTS]
     * times. A synchronous binding may keep running; retries join it and its slot stays occupied until completion.
     * Different candidates fail fast behind an abandoned holder, including globally when all slots are abandoned.
     */
    private suspend fun readStateWithinBudget(
        update: NotificationUpdateFfi,
        messageIdHex: String,
    ): NotificationCandidateState {
        // Capture the caller's per-update scope before candidateReads dispatches on its own scope.
        val readScope = currentNotificationUpdateReadScope(update.accountRef, update.groupIdHex)
        var state: NotificationCandidateState = NotificationCandidateState.Unknown
        repeat(NOTIFICATION_CANDIDATE_ATTEMPTS) {
            state =
                runCatchingCancellable {
                    candidateReads.read(
                        key = readKey(update, messageIdHex.lowercase()),
                        timeoutMillis = notificationCandidateTimeoutMillis,
                    ) { readState(update, messageIdHex, readScope) }
                }.getOrNull() ?: NotificationCandidateState.Unknown
            val undecided =
                state == NotificationCandidateState.Unknown ||
                    state == NotificationCandidateState.UnreadHiddenListUnavailable
            if (!undecided) return state
        }
        return state
    }

    /**
     * Resolves one governed candidate from its hidden mark, chat-list row and timeline record, off main. The record
     * is always looked up, first in the latest page and then in the wider reconciliation page, so a deletion MDK
     * already accepted is honoured even when nothing has been read yet or the removal mark did not survive a
     * restart. A message in a group this account has not accepted is withheld before its timeline is read, and an
     * unreadable pending-confirmation check fails closed as [NotificationCandidateState.Unknown]. An agent turn is
     * decided by [agentTurnState] instead of the read marker, since a later version updates its old row in place.
     * An unreadable hide list cannot clear the candidate, but MDK's own state is still read, so a message already
     * read, deleted or in an unaccepted group is settled without it.
     */
    @Suppress("ReturnCount") // Hidden, pending-invite and read-state outcomes each end the lookup at another read.
    private suspend fun readState(
        update: NotificationUpdateFfi,
        messageIdHex: String,
        readScope: NotificationUpdateReadScope? = null,
    ): NotificationCandidateState {
        val hidden =
            withContext(Dispatchers.IO) { host.hiddenMessageIds(update.accountRef, update.groupIdHex) }
        if (hidden?.any { it.equals(messageIdHex, ignoreCase = true) } == true) {
            return NotificationCandidateState.Removed
        }
        val row = host.chatListRow(update.accountRef, update.groupIdHex)
        if (unacceptedInvite(update.accountRef, update.groupIdHex, row)) {
            return NotificationCandidateState.PendingInvite
        }
        val latest =
            readScope?.takeLatestTimelinePage()
                ?: host.timelinePage(update.accountRef, update.groupIdHex, NOTIFICATION_CANDIDATE_PAGE_LIMIT)
        val page =
            if (latest.any { it.messageIdHex.equals(messageIdHex, ignoreCase = true) }) {
                latest
            } else {
                host.timelinePage(update.accountRef, update.groupIdHex, NOTIFICATION_RECONCILIATION_PAGE_LIMIT)
            }
        val turn =
            agentTurnState(
                update = update,
                messageIdHex = messageIdHex,
                page = page,
                row = row,
                refreshPage = {
                    host.timelinePage(update.accountRef, update.groupIdHex, NOTIFICATION_RECONCILIATION_PAGE_LIMIT)
                },
            ) { id ->
                host.timelineRow(update.accountRef, update.groupIdHex, id)
            }
        val state = turn ?: notificationCandidateState(messageIdHex, row, page)
        return if (hidden == null) state.withoutHideList() else state
    }

    /**
     * Whether [groupIdHex] is an invitation [accountRef] has not accepted. Only a chat-list [row] that says pending
     * is considered, and it is confirmed with the group record, because the row can lag an Accept and the first
     * message after accepting must still ring. A failed confirmation propagates so bounded callers retry once
     * before failing closed as [NotificationCandidateState.Unknown]. MDK should withhold these notifications itself
     * (mdk#3469), and this guard can go once it does.
     */
    private suspend fun unacceptedInvite(
        accountRef: String,
        groupIdHex: String,
        row: ChatListRowFfi?,
    ): Boolean {
        if (row?.pendingConfirmation != true) return false
        return host.groupPendingConfirmation(accountRef, groupIdHex)
    }

    /**
     * [unacceptedInvite] for an update the read state does not govern, such as a reaction or an admin change. The
     * blocking chat-row read runs through its own coordinator, so the serial listener stops waiting after
     * [notificationCandidateTimeoutMillis] even while the binding still runs, and an abandoned invite read never
     * holds the slot a message's read-state check needs. A transient row or group-record failure is retried once
     * within budget, and a state that still cannot be confirmed fails closed as [NotificationCandidateState.Unknown].
     */
    private suspend fun pendingInviteState(update: NotificationUpdateFfi): NotificationCandidateState {
        repeat(NOTIFICATION_CANDIDATE_ATTEMPTS) {
            runCatchingCancellable {
                pendingInviteReads.read(
                    readKey(update, PENDING_INVITE_READ),
                    notificationCandidateTimeoutMillis,
                ) {
                    val row = host.chatListRow(update.accountRef, update.groupIdHex)
                    if (unacceptedInvite(update.accountRef, update.groupIdHex, row)) {
                        NotificationCandidateState.PendingInvite
                    } else {
                        NotificationCandidateState.Unread
                    }
                }
            }.getOrNull()?.let { return it }
        }
        return NotificationCandidateState.Unknown
    }

    /** One read's identity under the current post and account-cache generations, so no read outlives either. */
    private fun readKey(
        update: NotificationUpdateFfi,
        slot: String,
    ) = NotificationCandidateReadKey(
        update.accountRef,
        update.groupIdHex.lowercase(),
        slot,
        host.notificationPostEpoch.capture(),
        host.profileCacheLifetime.capture(),
    )
}

/**
 * What this state, read from MDK alone, allows while the "Delete for me" list is unreadable (#5909). A failed agent
 * run has no card without its text, so it stays undecided.
 */
private fun NotificationCandidateState.withoutHideList(): NotificationCandidateState =
    when (this) {
        NotificationCandidateState.Unread -> NotificationCandidateState.UnreadHiddenListUnavailable
        is NotificationCandidateState.AgentFailure -> NotificationCandidateState.Unknown
        else -> this
    }

/** The candidate gate, reading MDK through this app state with the same calls and trace sections as before. */
internal fun WhiteNoiseAppState.newNotificationCandidateGate() =
    NotificationCandidateGate(
        notificationScope,
        object : NotificationCandidateGateHost {
            override val notificationPostEpoch get() = this@newNotificationCandidateGate.notificationPostEpoch
            override val profileCacheLifetime get() = this@newNotificationCandidateGate.profileCacheLifetime

            override fun isContentRemoved(
                accountRef: String,
                groupIdHex: String,
                messageIdHex: String,
            ) = notificationContentInvalidations.isRemoved(accountRef, groupIdHex, messageIdHex)

            override fun hiddenMessageIds(
                accountRef: String,
                groupIdHex: String,
            ) = hiddenMessageIdsInGroupOrNull(accountRef, groupIdHex)

            override suspend fun chatListRow(
                accountRef: String,
                groupIdHex: String,
            ) = marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(accountRef, groupIdHex) }

            override suspend fun groupPendingConfirmation(
                accountRef: String,
                groupIdHex: String,
            ) = marmotIo { groupDetails(accountRef, groupIdHex) }.group.pendingConfirmation

            override suspend fun timelinePage(
                accountRef: String,
                groupIdHex: String,
                limit: UInt,
            ) = notificationTimelinePage(accountRef, groupIdHex, limit)

            override suspend fun timelineRow(
                accountRef: String,
                groupIdHex: String,
                messageIdHex: String,
            ) = marmotIo { timelineRowById(accountRef, groupIdHex, messageIdHex) }
        },
    )

/** The stored timeline row for a notification's message, or null when it has no id or the read fails. */
internal suspend fun WhiteNoiseAppState.notificationTimelineRecord(update: NotificationUpdateFfi) =
    update.messageIdHex?.let { id ->
        runCatchingCancellable {
            notificationTimelinePage(update.accountRef, update.groupIdHex, NOTIFICATION_CANDIDATE_PAGE_LIMIT)
        }.getOrNull()
            ?.also { page ->
                currentNotificationUpdateReadScope(update.accountRef, update.groupIdHex)?.recordLatestTimelinePage(page)
            }?.firstOrNull { it.messageIdHex.equals(id, ignoreCase = true) }
    }

/** The conversation's latest timeline page of at most [limit] messages. */
internal suspend fun WhiteNoiseAppState.notificationTimelinePage(
    accountRef: String,
    groupIdHex: String,
    limit: UInt,
): List<TimelineMessageRecordFfi> =
    marmotIo {
        timelineMessages(
            accountRef,
            TimelineMessageQueryFfi.page(
                groupIdHex = groupIdHex,
                search = null,
                before = null,
                beforeMessageId = null,
                after = null,
                afterMessageId = null,
                limit = limit,
            ),
        ).messages
    }

/**
 * Runs [block] with a check that turns false once the conversation is opened, and stays false after it is left. It
 * registers like a card being prepared, so reading or removing the conversation turns it false too, while a sweep of
 * the conversation's expired messages does not.
 */
internal suspend fun <T> watchingConversationOpen(
    accountRef: String,
    groupIdHex: String,
    block: suspend (isUnopened: () -> Boolean) -> T,
): T =
    ConversationCardPostSynchronizer.withRegisteredShow(
        notificationTag = "${ConversationCardPostSynchronizer.WAIT_TAG_PREFIX}$accountRef:$groupIdHex",
        notificationId = 0,
        conversationScope = ConversationCardScope(accountRef, groupIdHex),
    ) { token -> block { ConversationCardPostSynchronizer.isShowNotDismissed(token) } }

/**
 * Re-checks a posted candidate before detached work rewrites its card (#2065, #3323). A candidate that became
 * read since its post has that card cancelled while it still shows this message, so a newer sibling survives;
 * a deleted or hidden one was already retracted. A state or hide list that cannot be read lets the rewrite proceed,
 * because the first post already found the message not hidden.
 */
internal suspend fun WhiteNoiseAppState.isNotificationCandidateStillUnread(
    update: NotificationUpdateFfi,
    phase: String,
): Boolean =
    when (notificationCandidateGate.state(update, phase)) {
        NotificationCandidateState.Unread,
        NotificationCandidateState.UnreadHiddenListUnavailable,
        NotificationCandidateState.Unknown,
        -> true
        NotificationCandidateState.Read -> {
            withContext(Dispatchers.Default) {
                localNotificationPresenter.cancelNotificationUpdateCardIfCurrent(update)
            }
            false
        }
        is NotificationCandidateState.AgentFailure,
        NotificationCandidateState.Removed,
        NotificationCandidateState.PendingInvite,
        -> false
    }
