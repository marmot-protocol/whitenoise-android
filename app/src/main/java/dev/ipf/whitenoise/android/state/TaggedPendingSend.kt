package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

/** A poll or sticker already shown in the chat as Pending, with what its submission to MDK needs. */
internal class TaggedPendingSend(
    val account: String,
    val token: String,
    val tags: List<List<String>>,
    val record: AppMessageRecordFfi,
    val timelineOrder: ULong,
    val finishReply: (restore: Boolean) -> Unit,
) {
    val key: String get() = "msg:$token"
}

/**
 * Shows a poll or sticker in the chat as Pending at once, also while another action holds the group's commit lock.
 * [describe] fills in its content, and [localPoll] is the poll its row draws until MDK's own row arrives. The reply
 * leaves the composer with it. A reply to a message that hasn't been sent yet gets the same notice as a text reply,
 * and null.
 */
internal fun ConversationController.showTaggedSend(
    account: String,
    reply: ReplySnapshot,
    localPoll: PollProjectionFfi? = null,
    describe: (AppMessageRecordFfi) -> AppMessageRecordFfi,
): TaggedPendingSend? {
    val replyTarget = replyTargetForSend(reply.targetMessageIdHex).getOrElse { return null }
    val token = UUID.randomUUID().toString()
    val record = describe(optimisticTextRecord(token, "", replyTarget, nowSeconds()))
    val order = insertPendingRow(record, localPoll = localPoll)
    optimisticSendPhases["msg:$token"] = OptimisticSendPhase.WAITING
    val finishReply = captureReplyRollback(reply)
    clearSentReply(reply)
    publishTimelineFromIndexes()
    return TaggedPendingSend(
        account = account,
        token = token,
        tags = replyTarget?.let(::replyMessageTags).orEmpty(),
        record = record,
        timelineOrder = order,
        finishReply = finishReply,
    )
}

/**
 * Submits [send] to MDK once the group's commit lock is free and [maySend] still allows it. MDK's own row replaces
 * the pending one by its client token. MDK owns delivery after durable admission, so a failure from then on, or one
 * that leaves the delivery unknown, keeps the row Pending as for text and returns true. When MDK certainly does not
 * hold it, the row goes, the reply comes back unless another one was picked since, and [onNotSent] gets the reason,
 * cancellation included, which then propagates. A send the user deleted returns false without a reason.
 */
@Suppress(
    "TooGenericExceptionCaught",
    "SuspendFunSwallowedCancellation", // Settles the pending row before rethrowing cancellation.
)
internal suspend fun ConversationController.submitTaggedSend(
    send: TaggedPendingSend,
    maySend: () -> Boolean = { canSendWithSeededMembership },
    onNotSent: (Throwable) -> Unit,
    submit: suspend MarmotInterface.(TaggedPendingSend) -> LocalSendAcceptanceFfi,
): Boolean {
    var restore = false
    return try {
        val summary = admitTaggedSend(send, maySend, submit)
        val settled = settleAcceptedTextSend(summary, send.key, send.token, send.record, send.timelineOrder)
        if (!settled.acceptedPending) optimisticSendPhases.remove(send.key)
        true
    } catch (_: OptimisticSendCancelledException) {
        discardCancelledSendAttempt(send.key, send.token)
        false
    } catch (failure: Throwable) {
        // Submitting stores the send without publishing it, so MDK's answer about it settles every kind of failure.
        val mayBeDelivered = optimisticSendIsMdkOwnedOrUnknown(send.key)
        if (mayBeDelivered) {
            publishTimelineFromIndexes()
        } else {
            discardOptimisticSend(send.key, send.token, OptimisticSendDiscard.ABANDONED)
            republishReopenedChat(send)
            restore = true
            onNotSent(failure)
        }
        if (failure is CancellationException) throw failure
        mayBeDelivered
    } finally {
        send.finishReply(restore)
    }
}

/** The pending rows are shared, but a chat reopened while [send] waited publishes its own list of them. */
private fun ConversationController.republishReopenedChat(send: TaggedPendingSend) {
    val newest = appState.conversationControllers.newestMatching(send.account, group.groupIdHex)
    if (newest !== this) newest?.publishTimelineFromIndexes()
}

/**
 * Hands [send] to MDK once the group's commit lock is free, unless the user deleted it while it waited. When that
 * fails or is cancelled, MDK is asked whether it took the send before the answer was lost, and a check that fails
 * leaves the outcome unknown. The lock is still held then, so a delete waits for the answer and cannot take back a
 * send that goes out.
 */
@Suppress(
    "TooGenericExceptionCaught",
    "SuspendFunSwallowedCancellation", // Every failure, cancellation too, is rethrown once MDK has answered.
)
private suspend fun ConversationController.admitTaggedSend(
    send: TaggedPendingSend,
    maySend: () -> Boolean,
    submit: suspend MarmotInterface.(TaggedPendingSend) -> LocalSendAcceptanceFfi,
): SendSummaryFfi {
    val groupId = group.groupIdHex
    return appState.withGroupCommitLock(send.account, groupId) {
        requireOptimisticSendNotCancelled(send.key)
        check(maySend())
        optimisticSendPhases[send.key] = OptimisticSendPhase.PRE_ACCEPTANCE
        var handedOver = false
        try {
            appState
                .marmotIo {
                    admitLocalSend(send.account, groupId, send.token, probeExistingAdmission = false) {
                        handedOver = true
                        submit(send)
                    }
                }.also { recordOptimisticSendAcceptance(send.key, it) }
        } catch (failure: Throwable) {
            if (handedOver) withContext(NonCancellable) { recordTaggedSendOwnership(send, groupId) }
            throw failure
        }
    }
}

/** Records whether MDK took [send] whose answer was lost, or that this can't be known. */
private suspend fun ConversationController.recordTaggedSendOwnership(
    send: TaggedPendingSend,
    groupId: String,
) {
    runCatchingCancellable { appState.marmotIo { localSendStatus(send.account, groupId, send.token) } }
        .onSuccess { status ->
            status.acceptedLocalSendSummary()?.let { recordOptimisticSendAcceptance(send.key, it) }
        }.onFailure { optimisticSendPhases[send.key] = OptimisticSendPhase.ACCEPTANCE_UNKNOWN }
}
