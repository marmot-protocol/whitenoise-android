package dev.ipf.whitenoise.android.state

import androidx.annotation.MainThread
import dev.ipf.whitenoise.android.media.editor.CoalescingMessageDraftWriter
import dev.ipf.whitenoise.android.media.editor.MessageDraftMergeReceipt
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.notifications.NotificationReplyDraft
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Adds an unsent notification reply to its chat's draft and reports whether it is there. One [requestKey] adds it once
 * per process. A request replayed in a new process adds it again, because losing the reply is worse than repeating it.
 */
internal suspend fun WhiteNoiseAppState.saveUnsentNotificationReply(
    target: NotificationTarget,
    requestKey: String,
    text: String,
): Boolean =
    withContext(Dispatchers.Main.immediate) {
        notificationReplyDraftHandoff.stageWhenReady(
            target.copy(replyDraft = NotificationReplyDraft(requestKey, text)),
            waitMillis = UNSENT_REPLY_SAVE_WAIT_MILLIS,
        ) { ensureNotificationActionRuntimeReady() }
    }

/** Background work has no navigation to hold up, so it outwaits a cold start's slow first writes. */
private const val UNSENT_REPLY_SAVE_WAIT_MILLIS = 60_000L

/** One process-local delivery receipt per accepted tap; MDK remains the only durable draft store. */
@MainThread
internal class NotificationReplyDraftHandoff(
    private val scope: CoroutineScope,
    private val writer: CoalescingMessageDraftWriter,
    private val store: DraftStore,
    private val available: (NotificationTarget) -> Boolean = { true },
    private val onFailed: () -> Unit = {},
    private val nowMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val onHydrated: () -> Unit,
) {
    private val deliveries = linkedMapOf<String, Delivery>()
    private val pending = linkedMapOf<String, PendingReply>()

    /**
     * Saves the target's reply and waits for it, up to [waitMillis] from this call when given, and otherwise up to the
     * one deadline that all navigation calls for this reply share. A cancelled waiter cannot cancel or replay an
     * already-started local save.
     */
    suspend fun stage(
        target: NotificationTarget,
        waitMillis: Long? = null,
    ): Boolean {
        val draft = target.replyDraft ?: return true
        val intake = pending.getOrPut(draft.id) { pendingReply(target) }
        val previous = deliveries[draft.id]?.result
        previous?.let { cached ->
            val retryable = cached.isCancelled || (cached.isCompleted && !awaitDelivery(cached))
            if (retryable) deliveries.remove(draft.id)
        }
        val record =
            deliveries.getOrPut(draft.id) {
                Delivery(target.accountRef, scope.async { deliver(intake) })
            }
        val delivery = record.result
        val remainingWait = waitMillis ?: (intake.deadlineMillis - nowMillis()).coerceAtLeast(0L)
        val applied = withTimeoutOrNull(remainingWait) { awaitDelivery(delivery) } == true
        if (applied || !available(target)) pending.remove(draft.id)
        if (!applied && delivery.isCompleted) deliveries.remove(draft.id, record)
        pruneReceipts()
        return applied
    }

    /**
     * Holds the target's reply while [ready] runs, then stages it. If [ready] fails, the reply stays for
     * [retryPending]. Signing out or wiping the account during [ready] drops it, even when the account comes back.
     */
    suspend fun stageWhenReady(
        target: NotificationTarget,
        waitMillis: Long,
        ready: suspend () -> Unit,
    ): Boolean {
        val held = target.replyDraft?.let { pending.getOrPut(it.id) { pendingReply(target) } }
        ready()
        return held?.retired != true && stage(target, waitMillis)
    }

    /** Recovery changes only a draft, never navigation; the original tap is already consumed. */
    suspend fun retryPending(
        accountRef: String,
        groupIdHex: String,
    ) {
        pending.values
            .map { it.target }
            .filter {
                it.accountRef == accountRef && it.groupIdHex == groupIdHex
            }.forEach { stage(it) }
    }

    /** Sign-out/wipe retires unsaved private input and cancels only that account's outstanding deliveries. */
    fun removeAccount(accountRef: String) {
        val pendingIds = pending.filterValues { it.target.accountRef == accountRef }.keys
        val deliveryIds = deliveries.filterValues { it.accountRef == accountRef }.keys
        val ids = pendingIds + deliveryIds
        ids.forEach { id ->
            pending.remove(id)?.retired = true
            deliveries.remove(id)?.result?.cancel()
        }
    }

    /** Starts the one navigation deadline that later calls for this reply share. */
    private fun pendingReply(target: NotificationTarget) = PendingReply(target, nowMillis() + HANDOFF_WAIT_MILLIS)

    /** Retire late successes before receipt eviction; report an actual failure only once, never on wait timeout. */
    private suspend fun deliver(intake: PendingReply): Boolean {
        val applied = persist(intake)
        val id = checkNotNull(intake.target.replyDraft).id
        if (applied || !available(intake.target)) {
            pending.remove(id, intake)
        } else if (!intake.failureReported) {
            intake.failureReported = true
            onFailed()
        }
        return applied
    }

    /** Retry only local persistence; exact proposed content recognizes an uncertain commit. */
    private suspend fun persist(intake: PendingReply): Boolean {
        val target = intake.target
        val text = checkNotNull(target.replyDraft).text
        var attempt = 0
        while (attempt < MAX_SAVE_ATTEMPTS && available(target)) {
            val completion =
                writer.mergeText(
                    target.accountRef,
                    target.groupIdHex,
                    text,
                    trimIncoming = false,
                    receipt = intake.receipt,
                )
            if (completion.result is MessageDraftMutationResult.Success) {
                if (available(target)) {
                    writer.hydrateMergedDraft(store, target.accountRef, target.groupIdHex, completion, onHydrated)
                    return true
                }
                break
            }
            attempt += 1
            if (attempt < MAX_SAVE_ATTEMPTS) delay(RETRY_DELAY_MILLIS)
        }
        return false
    }

    /** Bound completed delivery receipts without evicting active saves or the separate failed-save buffer. */
    private fun pruneReceipts() {
        while (deliveries.size > MAX_RECEIPTS) {
            val completed = deliveries.entries.firstOrNull { entry -> entry.value.result.isCompleted } ?: break
            deliveries.remove(completed.key)
        }
    }

    /** A cancelled save is a failed handoff; cancellation of this navigation caller must still propagate. */
    private suspend fun awaitDelivery(delivery: Deferred<Boolean>): Boolean =
        try {
            delivery.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }

    private class PendingReply(
        val target: NotificationTarget,
        val deadlineMillis: Long,
    ) {
        val receipt = MessageDraftMergeReceipt()
        var failureReported = false
        var retired = false
    }

    private class Delivery(
        val accountRef: String,
        val result: Deferred<Boolean>,
    )

    private companion object {
        const val MAX_RECEIPTS = 32
        const val MAX_SAVE_ATTEMPTS = 3
        const val RETRY_DELAY_MILLIS = 250L
        const val HANDOFF_WAIT_MILLIS = 3_000L
    }
}
