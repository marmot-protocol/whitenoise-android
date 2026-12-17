package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.notifications.NotificationMarkReadOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReactionSendOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReplyCommitProbe
import dev.ipf.whitenoise.android.notifications.NotificationReplyCompletionStore
import dev.ipf.whitenoise.android.notifications.NotificationReplyRecoveryBoundary
import dev.ipf.whitenoise.android.notifications.NotificationReplyRecoveryLookup
import dev.ipf.whitenoise.android.notifications.NotificationReplyRecoveryState
import dev.ipf.whitenoise.android.notifications.NotificationReplySendOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReplyTimelinePage
import dev.ipf.whitenoise.android.notifications.NotificationReplyTimelineRecord
import dev.ipf.whitenoise.android.notifications.normalizeNotificationReaction
import dev.ipf.whitenoise.android.notifications.notificationReactionOutcome
import dev.ipf.whitenoise.android.notifications.notificationReplyRecoveryBoundary
import dev.ipf.whitenoise.android.notifications.notificationReplySendWindowReady
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import dev.ipf.whitenoise.android.notifications.notificationReplyCommitProbe as probeNotificationReplyCommit

private const val NOTIFICATION_REPLY_SEND_WINDOW_POLL_MILLIS = 25L
private const val REPLY_LOG_GROUP_LENGTH = 8

/** Whether a notification reply names an account, a group and a well-formed message ID. */
private fun isValidNotificationTarget(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
): Boolean =
    accountRef.isNotBlank() &&
        groupIdHex.isNotBlank() &&
        ConversationController.HEX_MESSAGE_ID.matches(messageIdHex)

/**
 * Sends one notification reply exactly once, reporting an earlier attempt that already committed instead of
 * resending it, and refusing a reply over the outgoing limit before anything is sent.
 * [refusalAfterRecovery] lets the worker apply its current admission requirements once the recovery read finishes.
 */
internal suspend fun WhiteNoiseAppState.sendNotificationReply(
    accountRef: String,
    groupIdHex: String,
    afterMessageIdHex: String,
    text: String,
    completionStore: NotificationReplyCompletionStore,
    completionKey: String,
    recoveryScope: String,
    refusalAfterRecovery: () -> NotificationReplySendOutcome?,
): NotificationReplySendOutcome {
    val account = accountRef.takeIf { it.isNotBlank() } ?: return NotificationReplySendOutcome.NonRetryableFailure
    val group = groupIdHex.takeIf { it.isNotBlank() } ?: return NotificationReplySendOutcome.NonRetryableFailure
    val body =
        text.trim().takeIf { it.isNotEmpty() && ConversationController.HEX_MESSAGE_ID.matches(afterMessageIdHex) }
            ?: return NotificationReplySendOutcome.NonRetryableFailure
    return runCatchingCancellable {
        withGroupCommitLock(account, group) {
            val recoveryLookup =
                withContext(Dispatchers.IO) {
                    completionStore.recoveryLookup(completionKey)
                }
            val recoverySnapshot =
                when (recoveryLookup) {
                    NotificationReplyRecoveryLookup.NotStarted -> null
                    NotificationReplyRecoveryLookup.Indeterminate ->
                        return@withGroupCommitLock NotificationReplySendOutcome.RetryableFailure
                    is NotificationReplyRecoveryLookup.Ready -> recoveryLookup.snapshot
                }
            if (recoverySnapshot != null) {
                when (
                    notificationReplyCommitState(
                        account = account,
                        group = group,
                        recoveryState = recoverySnapshot.recoveryState,
                        nextAttemptBoundary = recoverySnapshot.nextAttemptBoundary,
                        text = body,
                    )
                ) {
                    NotificationReplyCommitProbe.Committed ->
                        return@withGroupCommitLock NotificationReplySendOutcome.AlreadyCommitted
                    NotificationReplyCommitProbe.Indeterminate ->
                        return@withGroupCommitLock NotificationReplySendOutcome.RetryableFailure
                    NotificationReplyCommitProbe.NotCommitted -> Unit
                }
            }
            refusalAfterRecovery()?.let { return@withGroupCommitLock it }
            // A reply queued before the limit or secret check existed is refused only now, once
            // the probe above has ruled out an earlier attempt that already committed it.
            outgoingNotificationReplyRefusal(body)?.let { return@withGroupCommitLock it }

            // A synthetic max-id cursor excludes every row in this wall-clock
            // second. Wait for the next second before asking MDK to build the
            // event so its random event id cannot sort below the lower bound.
            val recoveryBoundary = notificationReplyRecoveryBoundary(NotificationReplySendClock.nowMillis())
            val plannedBoundary =
                withContext(Dispatchers.IO) {
                    completionStore.plannedBoundary(recoveryScope, recoveryBoundary)
                } ?: return@withGroupCommitLock NotificationReplySendOutcome.RetryableFailure
            while (!notificationReplySendWindowReady(plannedBoundary, NotificationReplySendClock.nowMillis())) {
                currentCoroutineContext().ensureActive()
                delay(NOTIFICATION_REPLY_SEND_WINDOW_POLL_MILLIS)
            }

            var refusal = NotificationReplySendOutcome.BlockedByAppLock
            val summary =
                marmotIo(MarmotTraceSection.TEXT_SEND) {
                    if (!appLock.notificationActionsAllowed) return@marmotIo null
                    val persisted = completionStore.markStarted(completionKey, recoveryScope, plannedBoundary)
                    if (persisted == null) {
                        refusal = NotificationReplySendOutcome.RetryableFailure
                        return@marmotIo null
                    }
                    val inWindow = notificationReplySendWindowReady(persisted, NotificationReplySendClock.nowMillis())
                    if (!inWindow || !appLock.notificationActionsAllowed) {
                        refusal =
                            when {
                                !completionStore.retireUnsentAttempt(completionKey, persisted) ->
                                    NotificationReplySendOutcome.NonRetryableFailure
                                !inWindow -> NotificationReplySendOutcome.RetryableFailure
                                else -> NotificationReplySendOutcome.BlockedByAppLock
                            }
                        return@marmotIo null
                    }
                    sendText(account, group, body)
                } ?: return@withGroupCommitLock refusal
            // MDK assigns the app-event id before deciding whether this call
            // can publish it immediately. Persist it before returning either
            // outcome: after a process death, it is our durable proof that an
            // accepted-pending quick reply must never be sent a second time.
            val committedMessageId =
                summary.messageIds
                    .firstOrNull()
                    ?.takeIf { ConversationController.HEX_MESSAGE_ID.matches(it) }
                    ?: return@withGroupCommitLock NotificationReplySendOutcome.RetryableFailure
            val committed =
                withContext(Dispatchers.IO) {
                    completionStore.markCommittedMessage(completionKey, committedMessageId)
                }
            if (!committed) return@withGroupCommitLock NotificationReplySendOutcome.RetryableFailure
            committedReplyOutcome(summary.acceptDisposition)
        }
    }.onFailure {
        appStateDebug(it) {
            "notification reply failed for group=${group.take(REPLY_LOG_GROUP_LENGTH)}: ${it.readableMessage()}"
        }
    }.getOrElse(::notificationReplySendFailureOutcome)
        .also { refreshAfterCommittedReply(it) }
}

/** Even a pending accepted send is committed for notification retry purposes. */
private fun committedReplyOutcome(disposition: SendAcceptDispositionFfi) =
    if (disposition == SendAcceptDispositionFfi.ACCEPTED_PENDING) {
        NotificationReplySendOutcome.AcceptedPending
    } else {
        NotificationReplySendOutcome.Sent
    }

/** Schedule retained expiry before WorkManager relinquishes the process after an inline reply. */
private suspend fun WhiteNoiseAppState.refreshAfterCommittedReply(result: NotificationReplySendOutcome) {
    if (result == NotificationReplySendOutcome.Sent ||
        result == NotificationReplySendOutcome.AcceptedPending ||
        result == NotificationReplySendOutcome.AlreadyCommitted
    ) {
        retentionWakes.afterBackgroundChange(this)
    }
}

/** Returns a terminal refusal outcome when [body] violates length or outgoing-secret policy. */
private fun outgoingNotificationReplyRefusal(body: String): NotificationReplySendOutcome? =
    when {
        exceedsOutgoingMessageLimit(body) -> NotificationReplySendOutcome.TooLong
        OutgoingSecretDetector.detect(body) != null -> NotificationReplySendOutcome.ContainsSecret
        else -> null
    }

/** Sends a notification quick reaction and reports MDK's accept disposition, not an assumed publication. */
internal suspend fun WhiteNoiseAppState.sendNotificationReaction(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
    reaction: String,
): NotificationReactionSendOutcome {
    val emoji = normalizeNotificationReaction(reaction)
    if (!isValidNotificationTarget(accountRef, groupIdHex, messageIdHex) || emoji == null) {
        return NotificationReactionSendOutcome.NonRetryableFailure
    }
    return runCatchingCancellable {
        withGroupCommitLock(accountRef, groupIdHex) {
            val summary =
                marmotIo(MarmotTraceSection.MESSAGE_REACT) {
                    if (!appLock.notificationActionsAllowed) return@marmotIo null
                    reactToMessage(accountRef, groupIdHex, messageIdHex, emoji)
                } ?: return@withGroupCommitLock NotificationReactionSendOutcome.BlockedByAppLock
            notificationReactionOutcome(summary.acceptDisposition)
        }
    }.onFailure {
        appStateDebug(it) {
            "notification reaction failed for group=${groupIdHex.take(REPLY_LOG_GROUP_LENGTH)}: ${it.readableMessage()}"
        }
    }.getOrElse(::notificationReactionSendFailureOutcome)
}

/** Checks whether a notification reply already landed after the recovery boundary, so a retry never sends twice. */
private suspend fun WhiteNoiseAppState.notificationReplyCommitState(
    account: String,
    group: String,
    recoveryState: NotificationReplyRecoveryState,
    nextAttemptBoundary: NotificationReplyRecoveryBoundary?,
    text: String,
): NotificationReplyCommitProbe {
    val validBoundaries =
        listOfNotNull(recoveryState.boundary, nextAttemptBoundary)
            .all { ConversationController.HEX_MESSAGE_ID.matches(it.messageIdHex) }
    if (!validBoundaries) return NotificationReplyCommitProbe.Indeterminate
    return runCatchingCancellable {
        probeNotificationReplyCommit(
            recoveryState = recoveryState,
            nextAttemptBoundary = nextAttemptBoundary,
            text = text,
        ) { after, limit ->
            val page =
                marmotIo {
                    timelineMessages(
                        account,
                        TimelineMessageQueryFfi.page(
                            groupIdHex = group,
                            search = null,
                            before = null,
                            beforeMessageId = null,
                            after = after.timelineAt,
                            afterMessageId = after.messageIdHex,
                            limit = limit,
                        ),
                    )
                }
            NotificationReplyTimelinePage(
                records =
                    page.messages.map { record ->
                        NotificationReplyTimelineRecord(
                            timelineAt = record.timelineAt,
                            messageIdHex = record.messageIdHex,
                            sourceMessageIdHex = record.sourceMessageIdHex,
                            direction = record.direction,
                            plaintext = record.plaintext,
                            recipientConfirmed = record.recipientConfirmed,
                        )
                    },
                hasMoreAfter = page.hasMoreAfter,
            )
        }
    }.onFailure {
        appStateDebug(it) {
            "notification reply dedupe probe failed for group=${group.take(REPLY_LOG_GROUP_LENGTH)}: " +
                it.readableMessage()
        }
    }.getOrDefault(NotificationReplyCommitProbe.Indeterminate)
}

/** Records read state only when the notification mutation can reach the runtime. */
suspend fun WhiteNoiseAppState.markNotificationMessageRead(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
): Boolean =
    markNotificationMessageReadIfAllowed(accountRef, groupIdHex, messageIdHex) ==
        NotificationMarkReadOutcome.Marked

/**
 * Advances the native read cursor when [accountRef], [groupIdHex], and [messageIdHex] are valid
 * and App Lock allows notification mutations, distinguishing [NotificationMarkReadOutcome.Invalid]
 * targets from [NotificationMarkReadOutcome.RetryableOrLocked] lock denials and transient failures.
 */
internal suspend fun WhiteNoiseAppState.markNotificationMessageReadIfAllowed(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
): NotificationMarkReadOutcome {
    if (!isValidNotificationTarget(accountRef, groupIdHex, messageIdHex)) {
        return NotificationMarkReadOutcome.Invalid
    }
    return runCatchingCancellable {
        // The native cursor advances monotonically; an old tap cannot move it backwards.
        val result =
            marmotIo {
                if (appLock.notificationActionsAllowed) {
                    Result.success(markTimelineMessageRead(accountRef, groupIdHex, messageIdHex))
                } else {
                    null
                }
            }
        result?.let { admitted ->
            retentionWakes.afterBackgroundChange(this)
            val row = admitted.getOrThrow()
            if (!attachedChatList.applyChatListRowFromMarkRead(accountRef, row)) {
                reconcileAccountUnreadAfterNotificationMarkRead(accountRef, cursorAdvanced = row != null)
            }
            NotificationMarkReadOutcome.Marked
        } ?: NotificationMarkReadOutcome.RetryableOrLocked.Locked
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMAppState", "notification mark read failed", it)
    }.getOrDefault(NotificationMarkReadOutcome.RetryableOrLocked.RetryableFailure)
}

/**
 * Whether post-send mark-read retry queueing is suppressed for [accountRef] because that specific
 * account is tearing down, already departed or signed out in a loaded account list, or a full
 * erase-all-app-data run is active.
 */
internal fun WhiteNoiseAppState.isNotificationMarkReadRetrySuppressed(accountRef: String): Boolean =
    when {
        eraseAllAppData.running || accountSession.teardownSuppression.isSuppressed(accountRef) -> true
        !accountListLoaded -> false
        else -> accounts.firstOrNull { it.label == accountRef }?.signedOut != false
    }

/**
 * Reconcile a background [accountRef]'s per-account unread aggregate after
 * a successful notification-action mark-read whose authoritative row could
 * not fold into a bound [ChatsController]. Without this, the acting
 * account's avatar dot keeps presenting the stale pre-action count until an
 * unrelated refresh happens to land.
 *
 * When the read cursor provably advanced, the stored CONFIRMED value is
 * known-stale: retain the count but stop presenting it, so a failed refresh
 * degrades honestly instead of keeping a stale dot lit. Reconciliation then
 * reuses the same coalesced refresh path inbound notification updates use,
 * which publishes the authoritative post-action projection for exactly this
 * account and never touches other accounts' values.
 */
internal fun WhiteNoiseAppState.reconcileAccountUnreadAfterNotificationMarkRead(
    accountRef: String,
    cursorAdvanced: Boolean,
) {
    // The active account's projection is owned by its bound (or rebinding)
    // ChatsController and, on the notification-tap open path, by the
    // account-switch snapshot staging — both publish the authoritative
    // value themselves. Reconciling here would only add redundant refresh
    // traffic to the open path; the gap this closes is the account that has
    // no such owner: a background account acted on from the shade.
    if (accountRef == activeAccountRef) return
    if (cursorAdvanced) accountUnreadStore.markUnknown(accountRef)
    // Honor the same destructive-teardown suppression as inbound-update
    // maintenance: a wipe owns listener and scheduler restarts, and the
    // post-restore lifecycle refresh reconciles the retained value.
    if (networkNotificationRecoverySuppressed) return
    unreadRefreshScheduler.schedule(accountRef)
}
