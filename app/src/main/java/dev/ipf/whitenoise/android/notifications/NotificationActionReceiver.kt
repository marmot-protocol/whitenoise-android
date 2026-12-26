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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class NotificationActionReceiver : BroadcastReceiver() {
    /** Verifies inbound intent readability and cheap action envelope before calling [goAsync]. */
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val safeIntent = readableInboundIntent(intent) ?: return
        if (!hasPlausibleNotificationActionEnvelope(safeIntent)) return
        val appContext = context.applicationContext
        val pending = goAsync()
        launchInboundActionOrchestration(appContext, safeIntent, finish = pending::finish)
    }

    /**
     * Parses and verifies [intent]'s HMAC signature off the main thread under one shared monotonic
     * [budgetMs] deadline covering both token validation and dispatch. Guarantees [finish] runs
     * exactly once even if token validation blocks on I/O past [budgetMs], and prevents dispatch
     * after expiry even before the watchdog coroutine runs.
     */
    @Suppress("LongParameterList") // Testability seam for off-main signature parsing, clock, lock state, and finish.
    @VisibleForTesting
    internal fun launchInboundActionOrchestration(
        appContext: Context,
        intent: Intent,
        finish: () -> Unit,
        budgetMs: Long = GO_ASYNC_BUDGET_MS,
        parseAction: (Context, Intent) -> NotificationAction? = ::parseTrustedNotificationAction,
        deviceLocked: () -> Boolean = { isNotificationDeviceLocked(appContext) },
        dispatchAction: (suspend (NotificationAction) -> Unit)? = null,
        monotonicClockNanos: () -> Long = System::nanoTime,
    ) {
        // Keep token verification, receiver orchestration, and WorkManager persistence off Main;
        // workers hop to Main only for AppState mutations.
        val deadlineNanos = monotonicClockNanos() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val finished = AtomicBoolean(false)
        val finishOnce = { if (finished.compareAndSet(false, true)) finish() }
        val workJob =
            scope.launch {
                var parsedAction: NotificationAction? = null
                try {
                    val action = withContext(Dispatchers.IO) { parseAction(appContext, intent) } ?: return@launch
                    ensureActive()
                    if (finished.get() || monotonicClockNanos() >= deadlineNanos) return@launch
                    parsedAction = action
                    if (dispatchAction != null) {
                        dispatchAction(action)
                    } else {
                        dispatchNotificationAction(appContext, action, intent, deviceLocked)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (throwable: Throwable) {
                    logActionOrchestrationFailure(parsedAction, throwable)
                } finally {
                    finishOnce()
                    scope.cancel()
                }
            }
        scope.launch {
            val remainingNanos = (deadlineNanos - monotonicClockNanos()).coerceAtLeast(0L)
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            if (remainingMs > 0L) delay(remainingMs)
            if (finished.compareAndSet(false, true)) {
                notificationWarning("DMNotifyAction", "notification action timed out") {
                    "action=${intent.action}"
                }
                workJob.cancel()
                finish()
                scope.cancel()
            }
        }
    }

    /**
     * Runs one parsed action's enqueue orchestration off the main thread and guarantees [finish] is
     * invoked exactly once - on success, on failure, and when the enqueue overruns [budgetMs] - so the
     * broadcast's [android.content.BroadcastReceiver.PendingResult] can never leak past the receiver
     * deadline. Exposed with an injectable [finish] and budget because [goAsync]'s framework
     * PendingResult offers no completion observability under Robolectric.
     */
    @Suppress("LongParameterList") // Preserves the existing testability seam for parsed-action dispatch.
    @VisibleForTesting
    internal fun launchActionOrchestration(
        appContext: Context,
        action: NotificationAction,
        intent: Intent,
        finish: () -> Unit,
        budgetMs: Long = GO_ASYNC_BUDGET_MS,
        deviceLocked: () -> Boolean = { isNotificationDeviceLocked(appContext) },
        dispatchAction: suspend () -> Unit = {
            dispatchNotificationAction(appContext, action, intent, deviceLocked)
        },
    ) {
        launchInboundActionOrchestration(
            appContext = appContext,
            intent = intent,
            finish = finish,
            budgetMs = budgetMs,
            parseAction = { _, _ -> action },
            deviceLocked = deviceLocked,
            dispatchAction = { dispatchAction() },
        )
    }

    /** Dispatches one verified notification action after enforcing the device-lock boundary. */
    private suspend fun dispatchNotificationAction(
        appContext: Context,
        action: NotificationAction,
        intent: Intent,
        deviceLocked: () -> Boolean,
    ) {
        when {
            deviceLocked() ->
                when (action.kind) {
                    NotificationActionKind.REPLY ->
                        surfaceNotificationReplyFailure(
                            appContext,
                            action,
                            R.string.notification_action_device_unlock_required,
                        )
                    NotificationActionKind.REACT ->
                        showNotificationActionToast(appContext, R.string.notification_action_device_unlock_required)
                    NotificationActionKind.MARK_READ ->
                        surfaceMarkReadNotice(appContext, action, NotificationMarkReadNotice.DEVICE_LOCK)
                }
            action.kind == NotificationActionKind.REPLY -> enqueueReplyAction(appContext, action, intent)
            action.kind == NotificationActionKind.REACT -> enqueueReactionAction(appContext, action, intent)
            else -> enqueueMarkReadAction(appContext, action)
        }
    }

    /** Parses and verifies an inbound notification action intent against live revocable tokens off Main. */
    private fun parseTrustedNotificationAction(
        appContext: Context,
        intent: Intent,
    ): NotificationAction? {
        val tokens = NotificationTapTokens.create(appContext)
        return NotificationActions.parse(intent, tokens::isValidAction)
    }

    /** Logs an unexpected receiver orchestration failure without exposing sensitive message content. */
    private fun logActionOrchestrationFailure(
        action: NotificationAction?,
        throwable: Throwable,
    ) {
        notificationWarning("DMNotifyAction", "notification action failed kind=${action?.kind}", throwable) {
            val target = action?.target
            val group = target?.groupIdHex.orEmpty().take(LOGGED_GROUP_ID_PREFIX)
            val message = target?.messageIdHex.orEmpty().take(LOGGED_GROUP_ID_PREFIX)
            "group=$group message=$message"
        }
    }

    /**
     * Queues a typed reply. While App Lock refuses it, the queued work only saves the text to the chat's draft
     * (#5977), and that work shows the notice. This shows one only when nothing was queued.
     */
    private suspend fun enqueueReplyAction(
        appContext: Context,
        action: NotificationAction,
        intent: Intent,
    ) {
        val application = appContext as? WhiteNoiseApplication ?: return
        val sendAllowed = notificationActionsAllowed(application)
        val reply =
            RemoteInput
                .getResultsFromIntent(intent)
                ?.getCharSequence(NotificationActions.KEY_TEXT_REPLY)
                ?.toString()
                ?.trim()
                .orEmpty()
        if (reply.isBlank() && sendAllowed) return
        val refusalNotice =
            when {
                reply.isBlank() -> R.string.notification_action_unlock_required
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
        val enqueued =
            withContext(Dispatchers.IO) {
                NotificationReplyWorker.enqueue(appContext, action, reply, draftOnly = !sendAllowed)
            }
        if (!enqueued) keepUnqueuedReply(application, action, reply, sendAllowed)
    }

    /**
     * Keeps a reply that could not be queued. No work runs for it, so this broadcast puts the text in the chat's
     * draft and restores the card, which otherwise looks sent. The save belongs to the app: only the wait for it is
     * bounded, so a slow start can still finish it after the card is restored or the broadcast has ended.
     */
    private suspend fun keepUnqueuedReply(
        application: WhiteNoiseApplication,
        action: NotificationAction,
        reply: String,
        sendAllowed: Boolean,
    ) {
        var notice = if (sendAllowed) R.string.toast_send_failed else R.string.notification_action_unlock_required
        val save =
            application.appState.mutationsScope.async {
                saveUnsentReplyAsDraft(application, action.target, UUID.randomUUID().toString(), reply)
            }
        try {
            val saved = withTimeoutOrNull(UNQUEUED_REPLY_SAVE_WAIT_MS) { save.await() } == true
            if (saved) notice = R.string.notification_reply_saved_as_draft
        } finally {
            withContext(NonCancellable) { surfaceNotificationReplyFailure(application, action, notice) }
        }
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

    /** Checks App Lock admission, enqueues durable mark-read work, and dismisses the card immediately. */
    private suspend fun enqueueMarkReadAction(
        appContext: Context,
        action: NotificationAction,
    ) {
        val application = appContext as? WhiteNoiseApplication ?: return
        val actionStartedAtMs = System.currentTimeMillis()
        val outcome =
            withContext(Dispatchers.IO) {
                submitNotificationMarkRead(
                    action = action,
                    actionStartedAtMs = actionStartedAtMs,
                    notificationActionsAllowed = { notificationActionsAllowed(application) },
                    enqueueMarkRead = { queuedAction, startedAtMs ->
                        NotificationMarkReadWorker.enqueue(appContext, queuedAction, actionStartedAtMs = startedAtMs)
                    },
                    dismissNotification = { queuedAction, startedAtMs ->
                        dismissMarkReadNotification(
                            presenter = LocalNotificationPresenter(appContext),
                            action = queuedAction,
                            dismissalBaselineMs = startedAtMs,
                        )
                    },
                )
            }
        when (outcome) {
            NotificationMarkReadSubmissionOutcome.BlockedByAppLock ->
                surfaceMarkReadNotice(appContext, action, NotificationMarkReadNotice.APP_LOCK)
            NotificationMarkReadSubmissionOutcome.PersistenceFailed ->
                notificationWarning("DMNotifyAction", "failed to persist notification mark-read") {
                    "group=${action.target.groupIdHex.take(LOGGED_GROUP_ID_PREFIX)}"
                }
            NotificationMarkReadSubmissionOutcome.Rejected,
            NotificationMarkReadSubmissionOutcome.Submitted,
            -> Unit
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

internal enum class NotificationMarkReadSubmissionOutcome {
    Submitted,
    BlockedByAppLock,
    Rejected,
    PersistenceFailed,
}

/** Persist the durable mark-read worker before dismissing the acted-on card and older siblings. */
@Suppress("ReturnCount") // Guard outcomes must not mutate or dismiss the card.
internal suspend fun submitNotificationMarkRead(
    action: NotificationAction,
    actionStartedAtMs: Long = System.currentTimeMillis(),
    notificationActionsAllowed: suspend () -> Boolean,
    enqueueMarkRead: suspend (NotificationAction, Long) -> Boolean,
    dismissNotification: suspend (NotificationAction, Long) -> Unit,
): NotificationMarkReadSubmissionOutcome {
    if (action.kind != NotificationActionKind.MARK_READ || actionStartedAtMs <= 0L) {
        return NotificationMarkReadSubmissionOutcome.Rejected
    }
    if (!notificationActionsAllowed()) return NotificationMarkReadSubmissionOutcome.BlockedByAppLock
    if (!enqueueMarkRead(action, actionStartedAtMs)) {
        return NotificationMarkReadSubmissionOutcome.PersistenceFailed
    }
    dismissNotification(action, actionStartedAtMs)
    return NotificationMarkReadSubmissionOutcome.Submitted
}

/** Dismisses only the acted-on conversation card and older siblings while keeping other cards in the shade. */
internal fun dismissMarkReadNotification(
    presenter: LocalNotificationPresenter,
    action: NotificationAction,
    dismissalBaselineMs: Long,
) {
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
        notificationWarning("DMNotifyAction", "notification mark-read cleanup failed", failure) {
            "group=${action.target.groupIdHex.take(LOGGED_GROUP_ID_PREFIX)}"
        }
    }
}

/**
 * Clear the RemoteInput lifetime extension and then cancel only the card generation that offered the
 * selected reaction. Sibling cleanup uses the tap timestamp so work delayed by connectivity can never
 * consume newer events. Callers running as a post-dismissal fallback pass [restoreAttempts] = 1 so an
 * already-dismissed card does not burn 500ms of retries.
 */
internal suspend fun dismissReactedNotification(
    presenter: LocalNotificationPresenter,
    action: NotificationAction,
    reaction: String,
    dismissalBaselineMs: Long,
    restoreAttempts: Int = REPLY_DISMISS_RETRIES,
) {
    val handled =
        runCatchingCancellable {
            retryReplyCardRestore(attempts = restoreAttempts) {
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
private const val UNQUEUED_REPLY_SAVE_WAIT_MS = 5_000L
private const val GO_ASYNC_FINISH_MARGIN_MS = 300L
private const val LOGGED_GROUP_ID_PREFIX = 8
internal const val REPLY_DISMISS_RETRIES = 6
internal const val REPLY_DISMISS_RETRY_DELAY_MS = 100L
internal const val REPLY_DISMISS_SETTLE_MS = 350L
