package dev.ipf.whitenoise.android.notifications

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.core.app.RemoteInput
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.readableInboundIntent
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class NotificationActionReceiver : BroadcastReceiver() {
    /** Verifies inbound intent readability and live action signature before calling [goAsync]. */
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val safeIntent = readableInboundIntent(intent) ?: return
        val appContext = context.applicationContext
        val tokens = NotificationTapTokens.create(appContext)
        val action = NotificationActions.parse(safeIntent, tokens::isValidAction) ?: return
        val pending = goAsync()
        launchActionOrchestration(appContext, action, safeIntent, finish = pending::finish)
    }

    /**
     * Runs one parsed action's enqueue orchestration off the main thread and guarantees [finish] is
     * invoked exactly once - on success, on failure, and when the enqueue overruns [budgetMs] - so the
     * broadcast's [android.content.BroadcastReceiver.PendingResult] can never leak past the receiver
     * deadline. Exposed with an injectable [finish] and budget because [goAsync]'s framework
     * PendingResult offers no completion observability under Robolectric.
     */
    @VisibleForTesting
    internal fun launchActionOrchestration(
        appContext: Context,
        action: NotificationAction,
        intent: Intent,
        finish: () -> Unit,
        budgetMs: Long = GO_ASYNC_BUDGET_MS,
        deviceLocked: () -> Boolean = { isNotificationDeviceLocked(appContext) },
        dispatchAction: suspend () -> Unit = {
            when {
                deviceLocked() ->
                    when (action.kind) {
                        NotificationActionKind.REPLY ->
                            surfaceNotificationReplyFailure(
                                appContext,
                                action,
                                R.string.notification_action_unlock_required,
                            )
                        NotificationActionKind.REACT,
                        NotificationActionKind.MARK_READ,
                        -> showNotificationActionToast(appContext, R.string.notification_action_unlock_required)
                    }
                action.kind == NotificationActionKind.REPLY -> enqueueReplyAction(appContext, action, intent)
                action.kind == NotificationActionKind.REACT -> enqueueReactionAction(appContext, action, intent)
                else -> enqueueMarkReadAction(appContext, action)
            }
        },
    ) {
        // Keep receiver orchestration and WorkManager persistence off the main
        // thread; workers hop to main only for AppState mutations.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            try {
                val completed =
                    withTimeoutOrNull(budgetMs) {
                        dispatchAction()
                        true
                    }
                if (completed == null) {
                    notificationWarning("DMNotifyAction", "notification action timed out kind=${action.kind}") {
                        "group=${action.target.groupIdHex.take(LOGGED_GROUP_ID_PREFIX)}"
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (throwable: Throwable) {
                notificationWarning("DMNotifyAction", "notification action failed kind=${action.kind}", throwable) {
                    val group = action.target.groupIdHex.take(LOGGED_GROUP_ID_PREFIX)
                    val message =
                        action.target.messageIdHex
                            .orEmpty()
                            .take(LOGGED_GROUP_ID_PREFIX)
                    "group=$group message=$message"
                }
            } finally {
                finish()
                scope.cancel()
            }
        }
    }

    private suspend fun enqueueReplyAction(
        appContext: Context,
        action: NotificationAction,
        intent: Intent,
    ) {
        val application = appContext as? WhiteNoiseApplication ?: return
        if (!notificationActionsAllowed(application)) {
            surfaceNotificationReplyFailure(appContext, action, R.string.notification_action_unlock_required)
            return
        }
        val reply =
            RemoteInput
                .getResultsFromIntent(intent)
                ?.getCharSequence(NotificationActions.KEY_TEXT_REPLY)
                ?.toString()
                ?.trim()
                .orEmpty()
        if (reply.isBlank()) return
        val refusalNotice =
            when {
                // Refused before queueing: an over-limit reply is never stored and may not fit in work input.
                exceedsOutgoingMessageLimit(reply) -> R.string.toast_message_too_long
                // Refused before queueing: a private key requires the in-app confirmation dialog.
                OutgoingSecretDetector.detect(reply) != null -> R.string.notification_reply_secret_blocked
                else -> null
            }
        if (refusalNotice != null) {
            surfaceNotificationReplyFailure(appContext, action, refusalNotice)
            return
        }
        val enqueued = withContext(Dispatchers.IO) { NotificationReplyWorker.enqueue(appContext, action, reply) }
        if (!enqueued) showNotificationActionToast(appContext, R.string.toast_send_failed)
    }

    private suspend fun enqueueReactionAction(
        appContext: Context,
        action: NotificationAction,
        intent: Intent,
    ) {
        val application = appContext as? WhiteNoiseApplication ?: return
        val actionStartedAtMs = System.currentTimeMillis()
        val choices = withContext(Dispatchers.IO) { notificationActionQuickReactions(application, action) }
        val reaction = notificationReactionChoice(intent, choices) ?: return
        val outcome =
            withContext(Dispatchers.IO) {
                submitNotificationReaction(
                    action = action,
                    reaction = reaction,
                    actionStartedAtMs = actionStartedAtMs,
                    notificationActionsAllowed = { notificationActionsAllowed(application) },
                    enqueueReaction = { queuedAction, queuedReaction, startedAtMs ->
                        NotificationReactionWorker.enqueue(appContext, queuedAction, queuedReaction, startedAtMs)
                    },
                    dismissNotification = { queuedAction, queuedReaction, startedAtMs ->
                        dismissReactedNotification(
                            presenter = LocalNotificationPresenter(appContext),
                            action = queuedAction,
                            reaction = queuedReaction,
                            dismissalBaselineMs = startedAtMs,
                        )
                    },
                )
            }
        when (outcome) {
            NotificationReactionSubmissionOutcome.PersistenceFailed ->
                showNotificationActionToast(appContext, R.string.toast_reaction_failed)
            NotificationReactionSubmissionOutcome.BlockedByAppLock ->
                showNotificationActionToast(appContext, R.string.notification_action_unlock_required)
            NotificationReactionSubmissionOutcome.Rejected,
            NotificationReactionSubmissionOutcome.Submitted,
            -> Unit
        }
    }

    /** Checks App Lock admission before queueing the background mark-read worker. */
    private suspend fun enqueueMarkReadAction(
        appContext: Context,
        action: NotificationAction,
    ) {
        val application = appContext as? WhiteNoiseApplication ?: return
        if (!notificationActionsAllowed(application)) {
            showNotificationActionToast(appContext, R.string.notification_action_unlock_required)
            return
        }
        val enqueued = withContext(Dispatchers.IO) { NotificationMarkReadWorker.enqueue(appContext, action) }
        if (!enqueued) {
            notificationWarning("DMNotifyAction", "failed to persist notification mark-read") {
                "group=${action.target.groupIdHex.take(LOGGED_GROUP_ID_PREFIX)}"
            }
        }
    }
}

/** True while the device requires the user to unlock it (PIN, pattern, password or biometric). */
internal fun isNotificationDeviceLocked(context: Context): Boolean =
    (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceLocked == true

internal fun notificationReplyActionHandled(sent: Boolean): Boolean = sent

// The reaction PendingIntent is mutable so SystemUI can attach RemoteInput
// results. Accept only a normalized value from the current configured choices.
internal fun notificationReactionChoice(
    intent: Intent,
    allowedChoices: List<String>,
): String? {
    val results = RemoteInput.getResultsFromIntent(intent)
    val reaction =
        normalizeNotificationReaction(
            (
                results?.getCharSequence(NotificationActions.KEY_REACTION_CHOICE)
                    ?: results
                        ?.getCharSequence(NotificationActions.KEY_TEXT_REPLY)
                        ?.takeIf { NotificationActions.isInlineReactionChoice(intent) }
            )?.toString(),
        ) ?: NotificationActions.legacyReaction(intent)
    return reaction?.takeIf { it in allowedChoices }
}

internal enum class NotificationReactionSubmissionOutcome {
    Submitted,
    BlockedByAppLock,
    Rejected,
    PersistenceFailed,
}

/** Persist the encrypted mutation before changing visible notification state. */
@Suppress("ReturnCount") // Guard outcomes must not mutate or dismiss the card.
internal suspend fun submitNotificationReaction(
    action: NotificationAction,
    reaction: String,
    actionStartedAtMs: Long = System.currentTimeMillis(),
    notificationActionsAllowed: suspend () -> Boolean,
    enqueueReaction: suspend (NotificationAction, String, Long) -> Boolean,
    dismissNotification: suspend (NotificationAction, String, Long) -> Unit,
): NotificationReactionSubmissionOutcome {
    if (action.kind != NotificationActionKind.REACT || actionStartedAtMs <= 0L) {
        return NotificationReactionSubmissionOutcome.Rejected
    }
    val normalizedReaction =
        normalizeNotificationReaction(reaction) ?: return NotificationReactionSubmissionOutcome.Rejected
    if (!notificationActionsAllowed()) return NotificationReactionSubmissionOutcome.BlockedByAppLock
    if (!enqueueReaction(action, normalizedReaction, actionStartedAtMs)) {
        return NotificationReactionSubmissionOutcome.PersistenceFailed
    }
    dismissNotification(action, normalizedReaction, actionStartedAtMs)
    return NotificationReactionSubmissionOutcome.Submitted
}

/**
 * Clear the RemoteInput lifetime extension and then cancel only the card generation that offered the
 * selected reaction. Sibling cleanup uses the tap timestamp so work delayed by connectivity can never
 * consume newer events.
 */
internal suspend fun dismissReactedNotification(
    presenter: LocalNotificationPresenter,
    action: NotificationAction,
    reaction: String,
    dismissalBaselineMs: Long,
) {
    val handled =
        runCatchingCancellable {
            retryReplyCardRestore {
                presenter.markReactionHandledIfSameGeneration(
                    notificationTag = action.notificationTag,
                    notificationId = action.notificationId,
                    reactedMessageIdHex = action.target.messageIdHex,
                    reaction = reaction,
                )
            }
        }.getOrDefault(false)
    if (handled) delay(REPLY_DISMISS_SETTLE_MS)
    runCatchingCancellable {
        presenter.dismissActionNotificationAndOlderSiblings(
            notificationTag = action.notificationTag,
            notificationId = action.notificationId,
            actedMessageIdHex = action.target.messageIdHex,
            accountRef = action.target.accountRef,
            groupIdHex = action.target.groupIdHex,
            sinceMs = dismissalBaselineMs,
        )
    }.onFailure { failure ->
        notificationWarning("DMNotifyAction", "notification reaction cleanup failed", failure) {
            "group=${action.target.groupIdHex.take(LOGGED_GROUP_ID_PREFIX)}"
        }
    }
}

/**
 * Restores a replied card to a repliable state stamped with [notice] and shows [notice] as a toast.
 * The shade clears its reply field on send, so without this an unsent reply looks sent. Best-effort.
 */
internal suspend fun surfaceNotificationReplyFailure(
    context: Context,
    action: NotificationAction,
    @StringRes notice: Int,
) {
    withContext(NonCancellable) {
        val failureNotice = context.getString(notice)
        runCatching {
            val presenter = LocalNotificationPresenter(context)
            // Same bounded retry as the success-path re-post: the system applies the direct-reply lifetime
            // extension a beat after the reply broadcast, so a fast terminal failure can look before
            // the card is in the active set and must try again.
            retryReplyCardRestore {
                presenter.markDirectReplyFailed(
                    notificationTag = action.notificationTag,
                    notificationId = action.notificationId,
                    repliedMessageIdHex = action.target.messageIdHex,
                    failureNotice = failureNotice,
                )
            }
        }
        runCatching { showNotificationActionToast(context, notice) }
    }
}

/**
 * Bounded retry for restoring a replied conversation card, mirroring the success path's re-post loop:
 * the system applies the direct-reply lifetime extension a beat after the reply broadcast, so the first
 * look can miss the card. Returns true as soon as [restore] succeeds, false once the attempts are
 * exhausted (card gone or replaced - the caller's toast is then the only signal).
 */
internal suspend fun retryReplyCardRestore(
    attempts: Int = REPLY_DISMISS_RETRIES,
    retryDelayMs: Long = NotificationReplyDismissTiming.retryDelayMillis,
    restore: () -> Boolean,
): Boolean {
    repeat(attempts) { attempt ->
        if (restore()) return true
        if (attempt < attempts - 1) delay(retryDelayMs)
    }
    return false
}

internal fun notificationReplyDismissBudgetMs(
    retries: Int = REPLY_DISMISS_RETRIES,
    retryDelayMs: Long = REPLY_DISMISS_RETRY_DELAY_MS,
    settleMs: Long = REPLY_DISMISS_SETTLE_MS,
): Long = retries * retryDelayMs + settleMs

internal fun notificationReplySendPhaseBudgetMs(
    goAsyncBudgetMs: Long = GO_ASYNC_BUDGET_MS,
    dismissBudgetMs: Long = notificationReplyDismissBudgetMs(),
    finishMarginMs: Long = GO_ASYNC_FINISH_MARGIN_MS,
): Long = (goAsyncBudgetMs - dismissBudgetMs - finishMarginMs).coerceAtLeast(1L)

// The system applies FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY a beat after the
// reply broadcast fires, so the live notification may not be in the active set
// on the first look; retry the "reply handled" re-post a few times, then give
// NMS a moment to clear the extension before cancelling.
// Keep under the manifest receiver's ~10s goAsync() deadline, leaving margin for
// pending.finish() so a slow/cold send can't get the process killed mid-reply.
private const val GO_ASYNC_BUDGET_MS = 8_000L
private const val GO_ASYNC_FINISH_MARGIN_MS = 300L
private const val LOGGED_GROUP_ID_PREFIX = 8
internal const val REPLY_DISMISS_RETRIES = 6
internal const val REPLY_DISMISS_RETRY_DELAY_MS = 100L
internal const val REPLY_DISMISS_SETTLE_MS = 350L
