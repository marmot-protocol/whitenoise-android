package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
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
import dev.ipf.whitenoise.android.notifications.notificationReplyClientToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.ipf.whitenoise.android.notifications.notificationReplyCommitProbe as probeNotificationReplyCommit

private const val REPLY_LOG_GROUP_LENGTH = 8

/** Result of off-lock recovery before admitting a notification reply. */
private sealed interface NotificationReplyRecoveryResolution {
    /** Proceed to admission; [existingToken] is non-null when an uncommitted token attempt already exists. */
    data class Proceed(
        val existingToken: String? = null,
    ) : NotificationReplyRecoveryResolution

    /** Recovery already settled this attempt without calling native admission. */
    data class Resolved(
        val outcome: NotificationReplySendOutcome,
    ) : NotificationReplyRecoveryResolution
}

/** Off-lock preparation result before entering the per-group commit lock. */
private sealed interface NotificationReplyPreparation {
    data class Ready(
        val clientToken: String,
    ) : NotificationReplyPreparation

    data class Settled(
        val outcome: NotificationReplySendOutcome,
    ) : NotificationReplyPreparation
}

/** Whether a notification reply names an account, a group and a well-formed message ID. */
private fun isValidNotificationTarget(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
): Boolean =
    accountRef.isNotBlank() &&
        groupIdHex.isNotBlank() &&
        ConversationController.HEX_MESSAGE_ID.matches(messageIdHex)

/** Validated parameters for one notification reply attempt. */
private data class ValidatedNotificationReply(
    val account: String,
    val group: String,
    val key: String,
    val body: String,
)

/**
 * Sends one notification reply exactly once using a deterministic MDK client token derived from [completionKey].
 * Recovery probes, completion-store I/O, and policy checks run outside [withGroupCommitLock]; only the short native
 * admission runs under the per-group commit lock so concurrent foreground sends are never blocked behind scans or
 * wall-clock waits (#1752). [refusalAfterRecovery] lets the worker apply its current admission requirements once
 * recovery finishes.
 */
@Suppress("ReturnCount")
internal suspend fun WhiteNoiseAppState.sendNotificationReply(
    accountRef: String,
    groupIdHex: String,
    afterMessageIdHex: String,
    text: String,
    completionStore: NotificationReplyCompletionStore,
    completionKey: String,
    refusalAfterRecovery: () -> NotificationReplySendOutcome?,
): NotificationReplySendOutcome {
    val target =
        NotificationReplyRecoveryBridge.validateTarget(accountRef, groupIdHex, afterMessageIdHex, text, completionKey)
            ?: return NotificationReplySendOutcome.NonRetryableFailure
    val account = target.account
    val group = target.group
    val body = target.body
    val bridge = NotificationReplyRecoveryBridge
    val outcome =
        bridge.withAttemptLock(target.key) {
            runCatchingCancellable {
                val preparation = bridge.prepareAdmission(this, target, completionStore, refusalAfterRecovery)
                val clientToken =
                    when (preparation) {
                        is NotificationReplyPreparation.Settled -> return@runCatchingCancellable preparation.outcome
                        is NotificationReplyPreparation.Ready -> preparation.clientToken
                    }
                val admission =
                    try {
                        withGroupCommitLock(account, group) {
                            marmotIo(MarmotTraceSection.TEXT_SEND) {
                                if (!appLock.notificationActionsAllowed) {
                                    return@marmotIo NotificationReplyAdmission.BlockedByAppLock
                                }
                                val acceptance = sendTextWithClientToken(account, group, body, clientToken)
                                check(acceptance.clientToken == clientToken) {
                                    "local acceptance changed the caller token"
                                }
                                NotificationReplyAdmission.Admitted
                            }
                        }
                    } catch (failure: MarmotKitException) {
                        bridge.recoverAmbiguous(this, account, group, clientToken, failure)
                    }
                val settled =
                    if (admission == NotificationReplyAdmission.Admitted) {
                        awaitNotificationReplyEngineOwnership(account, group, clientToken)
                    } else {
                        admission
                    }
                bridge.finalizeAdmission(target.key, clientToken, settled, completionStore)
            }.onFailure {
                appStateDebug(it) {
                    "notification reply failed for group=${group.take(REPLY_LOG_GROUP_LENGTH)}: ${it.readableMessage()}"
                }
            }.getOrElse(::notificationReplySendFailureOutcome)
        }
    refreshAfterCommittedReply(outcome)
    return outcome
}

/** Off-lock recovery and ambiguous-admission probes for notification inline replies. */
private object NotificationReplyRecoveryBridge {
    private class AttemptGate {
        val mutex = Mutex()
        var holders: Int = 0
    }

    private val attemptGates = HashMap<String, AttemptGate>()

    /** Serializes overlapping worker attempts for the same [completionKey] strictly outside [withGroupCommitLock]. */
    suspend fun <T> withAttemptLock(
        completionKey: String,
        block: suspend () -> T,
    ): T {
        val gate =
            synchronized(attemptGates) {
                attemptGates.getOrPut(completionKey) { AttemptGate() }.also { it.holders += 1 }
            }
        return try {
            gate.mutex.withLock { block() }
        } finally {
            synchronized(attemptGates) {
                gate.holders -= 1
                if (gate.holders == 0 && attemptGates[completionKey] === gate) {
                    attemptGates.remove(completionKey)
                }
            }
        }
    }

    /** Runs off-lock recovery, policy refusals, and durable token-start persistence before native admission. */
    @Suppress("ReturnCount")
    suspend fun prepareAdmission(
        appState: WhiteNoiseAppState,
        target: ValidatedNotificationReply,
        completionStore: NotificationReplyCompletionStore,
        refusalAfterRecovery: () -> NotificationReplySendOutcome?,
    ): NotificationReplyPreparation {
        val body = target.body
        val recovery =
            recoverExisting(appState, target.account, target.group, body, completionStore, target.key)
        if (recovery is NotificationReplyRecoveryResolution.Resolved) {
            return NotificationReplyPreparation.Settled(recovery.outcome)
        }
        val existingToken = (recovery as NotificationReplyRecoveryResolution.Proceed).existingToken
        // A reply queued before the limit or secret check existed is refused only now, once
        // recovery above has ruled out an earlier attempt that already committed it.
        val refusal = refusalAfterRecovery() ?: outgoingNotificationReplyRefusal(body)
        if (refusal != null) {
            if (existingToken != null) {
                withContext(Dispatchers.IO) { completionStore.retireUnsentTokenAttempt(target.key, existingToken) }
            }
            return NotificationReplyPreparation.Settled(refusal)
        }
        val clientToken = existingToken ?: notificationReplyClientToken(target.key)
        val started =
            if (existingToken != null) {
                true
            } else {
                withContext(Dispatchers.IO) { completionStore.markStartedWithToken(target.key, clientToken) }
            }
        return if (started) {
            NotificationReplyPreparation.Ready(clientToken)
        } else {
            NotificationReplyPreparation.Settled(NotificationReplySendOutcome.RetryableFailure)
        }
    }

    /** Persists committed message ID or retires an uncommitted token attempt after native admission finishes. */
    @Suppress("ReturnCount")
    suspend fun finalizeAdmission(
        completionKey: String,
        clientToken: String,
        admission: NotificationReplyAdmission,
        completionStore: NotificationReplyCompletionStore,
    ): NotificationReplySendOutcome {
        val summary =
            when (admission) {
                NotificationReplyAdmission.BlockedByAppLock -> {
                    withContext(Dispatchers.IO) { completionStore.retireUnsentTokenAttempt(completionKey, clientToken) }
                    return NotificationReplySendOutcome.BlockedByAppLock
                }
                NotificationReplyAdmission.Admitted, NotificationReplyAdmission.Indeterminate ->
                    return NotificationReplySendOutcome.DeliveryNotConfirmed
                NotificationReplyAdmission.Rejected -> return NotificationReplySendOutcome.NonRetryableFailure
                is NotificationReplyAdmission.Accepted -> admission.summary
            }
        val committedMessageId =
            summary.messageIds.firstOrNull()?.takeIf(ConversationController.HEX_MESSAGE_ID::matches)
                ?: return NotificationReplySendOutcome.RetryableFailure
        val committed =
            withContext(Dispatchers.IO) { completionStore.markCommittedMessage(completionKey, committedMessageId) }
        return if (committed) {
            committedReplyOutcome(summary.acceptDisposition)
        } else {
            NotificationReplySendOutcome.RetryableFailure
        }
    }

    /** Validates notification reply target fields before starting recovery or transport work. */
    fun validateTarget(
        accountRef: String,
        groupIdHex: String,
        afterMessageIdHex: String,
        text: String,
        completionKey: String,
    ): ValidatedNotificationReply? {
        val body = text.trim()
        val valid =
            isValidNotificationTarget(accountRef, groupIdHex, afterMessageIdHex) &&
                completionKey.isNotBlank() &&
                body.isNotEmpty()
        return if (valid) ValidatedNotificationReply(accountRef, groupIdHex, completionKey, body) else null
    }

    /** Returns the resolved outcome if [completionKey] already reached a terminal completed or abandoned state. */
    private suspend fun terminalOutcome(
        completionStore: NotificationReplyCompletionStore,
        completionKey: String,
    ): NotificationReplySendOutcome? =
        withContext(Dispatchers.IO) {
            when {
                completionStore.isCompleted(completionKey) -> NotificationReplySendOutcome.AlreadyCommitted
                completionStore.abandonedOutcome(completionKey) != null ->
                    NotificationReplySendOutcome.NonRetryableFailure
                else -> null
            }
        }

    /**
     * Checks off-lock whether [completionKey] already started and whether MDK (or a pre-upgrade timeline boundary)
     * already owns or rejected it.
     */
    @Suppress("LongParameterList", "ReturnCount")
    suspend fun recoverExisting(
        appState: WhiteNoiseAppState,
        account: String,
        group: String,
        body: String,
        completionStore: NotificationReplyCompletionStore,
        completionKey: String,
    ): NotificationReplyRecoveryResolution {
        terminalOutcome(completionStore, completionKey)?.let {
            return NotificationReplyRecoveryResolution.Resolved(it)
        }
        return when (val lookup = withContext(Dispatchers.IO) { completionStore.recoveryLookup(completionKey) }) {
            NotificationReplyRecoveryLookup.NotStarted -> NotificationReplyRecoveryResolution.Proceed()
            NotificationReplyRecoveryLookup.Indeterminate ->
                NotificationReplyRecoveryResolution.Resolved(NotificationReplySendOutcome.RetryableFailure)
            is NotificationReplyRecoveryLookup.TokenAttempt -> {
                val savedId = lookup.committedMessageIdHex
                if (savedId != null && ConversationController.HEX_MESSAGE_ID.matches(savedId)) {
                    NotificationReplyRecoveryResolution.Resolved(NotificationReplySendOutcome.AlreadyCommitted)
                } else {
                    val statusOutcome =
                        probeTokenStatus(appState, account, group, lookup.clientToken, completionStore, completionKey)
                    statusOutcome?.let(NotificationReplyRecoveryResolution::Resolved)
                        ?: NotificationReplyRecoveryResolution.Proceed(existingToken = lookup.clientToken)
                }
            }
            is NotificationReplyRecoveryLookup.Ready -> {
                when (
                    legacyCommitState(
                        appState = appState,
                        account = account,
                        group = group,
                        recoveryState = lookup.snapshot.recoveryState,
                        nextAttemptBoundary = lookup.snapshot.nextAttemptBoundary,
                        text = body,
                    )
                ) {
                    NotificationReplyCommitProbe.Committed ->
                        NotificationReplyRecoveryResolution.Resolved(NotificationReplySendOutcome.AlreadyCommitted)
                    NotificationReplyCommitProbe.Indeterminate ->
                        NotificationReplyRecoveryResolution.Resolved(NotificationReplySendOutcome.RetryableFailure)
                    NotificationReplyCommitProbe.NotCommitted -> NotificationReplyRecoveryResolution.Proceed()
                }
            }
        }
    }

    /** Queries MDK's local-send ledger off-lock for a token-keyed retry and awaits engine handoff if still queued. */
    @Suppress("LongParameterList", "ReturnCount")
    suspend fun probeTokenStatus(
        appState: WhiteNoiseAppState,
        account: String,
        group: String,
        clientToken: String,
        completionStore: NotificationReplyCompletionStore,
        completionKey: String,
    ): NotificationReplySendOutcome? {
        val probe = appState.readLocalSendStatus(account, group, clientToken)
        if (probe.isFailure) return NotificationReplySendOutcome.DeliveryNotConfirmed
        val status = probe.getOrNull()
        val settled =
            when {
                status.isTerminalLocalSendFailure -> NotificationReplyAdmission.Rejected
                status is LocalSendStatusFfi.Queued ->
                    appState.awaitNotificationReplyEngineOwnership(account, group, clientToken)
                else -> status.engineOwnedLocalSendSummary()?.let(NotificationReplyAdmission::Accepted) ?: return null
            }
        return when (settled) {
            is NotificationReplyAdmission.Accepted -> {
                val committedId =
                    settled.summary.messageIds
                        .firstOrNull()
                        ?.takeIf(ConversationController.HEX_MESSAGE_ID::matches)
                if (committedId != null) {
                    withContext(Dispatchers.IO) { completionStore.markCommittedMessage(completionKey, committedId) }
                }
                NotificationReplySendOutcome.AlreadyCommitted
            }
            NotificationReplyAdmission.Rejected -> NotificationReplySendOutcome.NonRetryableFailure
            NotificationReplyAdmission.Admitted,
            NotificationReplyAdmission.Indeterminate,
            NotificationReplyAdmission.BlockedByAppLock,
            -> NotificationReplySendOutcome.DeliveryNotConfirmed
        }
    }

    /** Resolves an ambiguous [MarmotKitException] off the group commit lock via MDK's local-send status ledger. */
    @Suppress("ReturnCount")
    suspend fun recoverAmbiguous(
        appState: WhiteNoiseAppState,
        account: String,
        group: String,
        clientToken: String,
        failure: MarmotKitException,
    ): NotificationReplyAdmission {
        val probe = appState.readLocalSendStatus(account, group, clientToken)
        if (probe.isFailure) return NotificationReplyAdmission.Indeterminate
        val status = probe.getOrNull()
        return when {
            status.isTerminalLocalSendFailure -> NotificationReplyAdmission.Rejected
            status is LocalSendStatusFfi.Queued -> NotificationReplyAdmission.Admitted
            else -> status.engineOwnedLocalSendSummary()?.let(NotificationReplyAdmission::Accepted) ?: throw failure
        }
    }

    /** Checks whether a legacy pre-upgrade boundary reply already landed so a retry never sends twice. */
    @Suppress("LongParameterList")
    suspend fun legacyCommitState(
        appState: WhiteNoiseAppState,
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
                    appState.marmotIo {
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
                                clientToken = record.clientToken,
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
