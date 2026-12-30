package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import kotlinx.coroutines.CancellationException

/** A wipe can discard the row even if it fails to sign the account out. */
internal fun ConversationController.requireComposerArtworkSendRow(optimisticKey: String) {
    requireOptimisticSendNotCancelled(optimisticKey)
    if (optimisticKey !in optimisticMessages) throw OptimisticSendCancelledException()
}

/** Fences artwork publication by native client and sending account while preserving a pre-admission Retry. */
internal fun ConversationController.requireComposerArtworkSendOwner(
    account: String,
    optimisticKey: String,
) {
    requireComposerArtworkSendRow(optimisticKey)
    // A wipe retires only its account's retained sends, even when it advances the UI generation.
    val accountIsSignedIn = appState.accounts.any { it.label == account && !it.signedOut }
    if (appState.marmotOrNull() !== conversationMarmot || !accountIsSignedIn) {
        throw CancellationException("composer artwork owner changed")
    }
    // Sign-out can fail while leaving this account and its pending row in place.
    check(!appState.accountSession.teardownSuppression.isSuppressed(account)) {
        "composer artwork publication refused during account teardown"
    }
}

/** Reuse durable acceptance, or check the live model immediately before publishing a new send. */
@Suppress("LongParameterList")
internal suspend fun ConversationController.publishAdmittedComposerText(
    account: String,
    replyTarget: String?,
    text: String,
    clientToken: String,
    probeExistingAdmission: Boolean,
    input: ComposerSendInput,
    optimisticKey: String,
    checkModel: (suspend () -> Unit)?,
): SendSummaryFfi {
    input.recovered?.let { return it }
    if (input.artwork.isEmpty() || textPublisher != null) checkModel?.invoke()
    return textPublisher?.invoke(replyTarget, account, group.groupIdHex, text)
        ?: publishComposerTextOnce(
            account,
            replyTarget,
            text,
            clientToken,
            probeExistingAdmission,
            input.artwork,
            optimisticKey,
            checkModel,
        )
}

/**
 * The account a composer text send runs as, or null when a guard refuses it. Every guard runs before any
 * optimistic bubble exists, so a refused send keeps the composer's text.
 */
internal fun ConversationController.textSendAccount(
    text: String,
    trimmed: String,
): String? {
    val accountRef = conversationAccountRef
    return when {
        showsBlockedLeave -> {
            // Dictation's send action and the in-conversation wave and location shares reach here without the
            // composer gate, so say why.
            if (text.isNotBlank()) appState.presentTransient(blockedLeaveHint(), kind = TransientNoticeKind.Information)
            null
        }
        dmPeerBlocked || group.pendingConfirmation -> null
        exceedsOutgoingMessageLimit(trimmed) -> {
            // Sends and edits both stop here, before any optimistic bubble, so the composer keeps its text.
            appState.present(R.string.toast_message_too_long)
            null
        }
        !canAcceptTextSend(
            accountRef = accountRef,
            trimmed = trimmed,
            membersVerified = membersVerified,
            isSelfMember = isSelfMember,
            seededSelfMember = seededSelfMember,
            selfLeft = selfMembership.selfLeft,
            unrecoverable = group.unrecoverable,
            disbanding = group.disbanding,
            disbanded = group.isRetired,
        ) -> {
            presentMembershipVerifyingNotice(accountRef, trimmed)
            null
        }
        // Non-null guaranteed by canAcceptTextSend above.
        else -> requireNotNull(accountRef)
    }
}

/**
 * A positive seeded member is accepted during refresh. A visible composer can still reach the send guard from a
 * genuinely unknown notification-open state; preserve the draft and surface that the handoff has not started
 * instead of dropping it silently.
 */
private fun ConversationController.presentMembershipVerifyingNotice(
    accountRef: String?,
    trimmed: String,
) {
    val sendHasContent = accountRef != null && trimmed.isNotEmpty()
    val membershipUnknown = !membersVerified && !seededSelfMember && !selfMembership.selfLeft
    val groupCanEventuallySend =
        !dmPeerBlocked && !group.pendingConfirmation && !group.unrecoverable && !group.disbanding && !group.isRetired
    if (sendHasContent && membershipUnknown && groupCanEventuallySend) {
        appState.present(R.string.toast_send_membership_verifying)
    }
}

/**
 * Inserts and publishes the Pending bubble for a new text send with client token [tempId], registers its
 * durable-acceptance callback and reserves its chat-list position.
 */
internal fun ConversationController.insertOptimisticTextSend(
    tempId: String,
    trimmed: String,
    replyTarget: String?,
    onDurablyAccepted: () -> Unit,
): OptimisticTextSendRow {
    val optimistic = optimisticTextRecord(tempId, trimmed, replyTarget, nowSeconds())
    val mayHaveEmojiArtwork =
        emojiSendApplies(textPublisher != null) && ':' in trimmed && Nip30Emoji.shortcodesIn(trimmed).isNotEmpty()
    val optimisticOrder = insertPendingRow(optimistic, mayHaveEmojiArtwork)
    val optimisticKey = "msg:$tempId"
    durableAcceptanceCallbacks[optimisticKey] = onDurablyAccepted
    val chatListPreviewReserved =
        appState
            .boundChats(conversationAccountRef)
            ?.reserveOptimisticSentPreview(
                group.groupIdHex,
                tempId,
            ) == true
    InteractionPerformance.begin(PerformanceInteraction.TEXT_SEND_BUBBLE, rowKey = optimisticKey)
    publishTimelineFromIndexes()
    return OptimisticTextSendRow(optimisticKey, tempId, optimistic, optimisticOrder, chatListPreviewReserved)
}

/** Adds the Pending row of a send whose client token is [record]'s id, and returns its place in the timeline. */
internal fun ConversationController.insertPendingRow(
    record: AppMessageRecordFfi,
    mayHaveEmojiArtwork: Boolean = false,
    localPoll: PollProjectionFfi? = null,
): ULong {
    val tempId = record.messageIdHex
    val key = "msg:$tempId"
    val order = nextOptimisticTimelineOrder()
    optimisticMessages[key] =
        TimelineMessage(
            key,
            record,
            MessageStatus.Pending,
            timelineOrder = order,
            retentionAtSendSeconds = rememberRetentionAtSend(tempId, group.disappearingMessageSecs),
            mayHaveEmojiArtwork = mayHaveEmojiArtwork,
            localPoll = localPoll,
        )
    optimisticSendPhases[key] = OptimisticSendPhase.PRE_ACCEPTANCE
    messageById[tempId] = record
    return order
}

/** The record a new text send's bubble shows until MDK's projection replaces it. */
internal fun ConversationController.optimisticTextRecord(
    tempId: String,
    trimmed: String,
    replyTarget: String?,
    now: ULong,
): AppMessageRecordFfi =
    AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = tempId,
        direction = "sent",
        groupIdHex = group.groupIdHex,
        sender = conversationAccountIdHex ?: "",
        plaintext = trimmed,
        // Publish with an empty AST so the bubble reaches the very next
        // frame without first suspending on the parse FFI's IO hop — a
        // congested IO lane used to hold the whole bubble hostage. An
        // empty document renders the plaintext unstyled;
        // hydrateOptimisticSendMarkdown below rebinds the styled
        // document the projected record will carry.
        contentTokens = EMPTY_MARKDOWN_DOCUMENT,
        kind = 9uL,
        tags =
            replyTarget
                ?.let {
                    listOf(MessageProjector.eventTag(it), MessageProjector.quoteTag(it))
                }.orEmpty(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = now,
        receivedAt = now,
        sticker = null,
    )

/**
 * Publishes the reserved chat-list preview with the bubble's completed [presented] document. Keep the prior
 * chat-list row while the parser is in flight. The optimistic preview is published only with a completed document,
 * never as a raw frame followed by a styled replacement (#2411). An empty/failed parse publishes one stable
 * plaintext fallback only after the attempt completes. This step does not suspend: it checks cancellation and
 * applies on this controller's context, so a cancel cannot interleave, and a native publish holding the commit lock
 * cannot delay styling.
 */
internal fun ConversationController.applyOptimisticSendPreview(
    row: OptimisticTextSendRow,
    presented: AppMessageRecordFfi,
    trace: PerformanceTrace?,
) {
    requireOptimisticSendNotCancelled(row.key)
    val previewApplied =
        row.chatListPreviewReserved &&
            appState
                .boundChats(conversationAccountRef)
                ?.applyReservedOptimisticSentPreview(
                    group.groupIdHex,
                    sentPreview(row.tempId, row.record.plaintext, presented.contentTokens, row.record.recordedAt),
                ) == true
    if (!previewApplied) {
        // No bound row to bump (pre-first-frame open, brand-new group,
        // account-pinned window) — the engine echo will still update the
        // list, but keep the drop visible in the send trace.
        sendTrace(trace, PerformancePhase.CHAT_LIST_PREVIEW_DROPPED, result = PerformanceResult.FAILURE)
    }
}

/**
 * Settles a first text send whose admission or presentation threw. Cancellation rethrows after its cleanup;
 * every other outcome is final for this attempt. [presented] is the bubble's latest record.
 */
@Suppress("LongParameterList") // The host attempt and caller callback stay with send's own lifetime.
internal fun ConversationController.handleTextSendFailure(
    throwable: Throwable,
    row: OptimisticTextSendRow,
    presented: AppMessageRecordFfi,
    account: String,
    trace: PerformanceTrace?,
    sendHostAttempt: HostPerformanceAttempt,
    onTerminalFailure: () -> Unit,
) {
    if (throwable is OptimisticSendCancelledException) {
        sendHostAttempt.cancel()
        discardCancelledSendAttempt(row.key, row.tempId)
        onTerminalFailure()
        return
    }
    retireCancelledSendTombstone(throwable, row.key)
    if (throwable is CancellationException) sendHostAttempt.cancel()
    throwable.rethrowIfCancellation()
    when {
        throwable.isUseAfterEviction() -> {
            sendHostAttempt.failure()
            // The engine realized our own eviction while replaying to send:
            // we are no longer a member, so this message can never publish.
            // Drop the optimistic bubble (a retry would only re-fail) and
            // flip to the read-only removed state — the same realization the
            // conversation-open and refresh paths perform — instead of
            // surfacing the raw backend error.
            discardOptimisticSend(row.key, row.tempId, OptimisticSendDiscard.ABANDONED)
            markActiveAccountRemovedFromMembers(account)
            onTerminalFailure()
        }
        isAmbiguousRelayDeliveryError(throwable) -> {
            sendHostAttempt.unavailable()
            // The event may already be on a relay. Preserve both the
            // optimistic bubble and chat-list preview as Pending, then let
            // an authoritative projection or MDK convergence settle it.
            // Calling textPublisher again here could mint a duplicate.
            markTextDeliveryUncertain(row.key, row.tempId, trace)
            Log.w(
                "ConversationController",
                "message delivery uncertain; keeping pending type=${throwable.javaClass.simpleName}",
            )
            publishTimelineFromIndexes()
        }
        optimisticSendIsMdkOwnedOrUnknown(row.key) -> {
            sendHostAttempt.unavailable()
            publishTimelineFromIndexes()
        }
        else -> failTextSend(throwable, row, presented, trace, sendHostAttempt, onTerminalFailure)
    }
}

/** Keeps a definitely failed first send visible as a Failed row and reports the failure. */
@Suppress("LongParameterList") // The host attempt and caller callback stay with send's own lifetime.
private fun ConversationController.failTextSend(
    throwable: Throwable,
    row: OptimisticTextSendRow,
    presented: AppMessageRecordFfi,
    trace: PerformanceTrace?,
    sendHostAttempt: HostPerformanceAttempt,
    onTerminalFailure: () -> Unit,
) {
    // The bubble stays visible as Failed — the row must agree instead
    // of silently reverting to the prior message.
    failOptimisticChatListPreview(row.tempId)
    retainFailedOptimisticTextSend(
        optimisticMessages = optimisticMessages,
        messageById = messageById,
        key = row.key,
        optimistic = presented,
        timelineOrder = row.order,
    )
    optimisticSendPhases[row.key] = OptimisticSendPhase.FAILED
    suppressUnpublishedCopiesOf(presented)
    publishTimelineFromIndexes()
    sendTrace(
        trace,
        PerformancePhase.SEND_FAILED,
        result = PerformanceResult.FAILURE,
    )
    appState.pendingSendDiagnostics.forget(row.tempId)
    sendHostAttempt.failure()
    if (throwable !is AgentModelPromptHeld) presentSendFailure(appState, throwable, sendFailureAttempt(row.key))
    onTerminalFailure()
}
