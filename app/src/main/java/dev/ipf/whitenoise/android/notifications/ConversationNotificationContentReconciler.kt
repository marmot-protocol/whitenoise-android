package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.EXTRA_GENERATION
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.dismissalTime

private const val RECONCILIATION_LOG_GROUP_LENGTH = 8
private const val SWEEP_REWRITE_PACE_BUDGET_MILLIS = 1_500L

/**
 * One app-owned conversation card in the tray: its stamped newest message, card kind, the time of its oldest
 * retained entry, and the message id of each retained entry, null where an entry carries none.
 */
internal data class ActiveConversationCard(
    val accountRef: String,
    val groupIdHex: String,
    val messageIdHex: String?,
    val isMessageCard: Boolean,
    val isMentionCard: Boolean,
    val contentSinceMs: Long,
    val entryMessageIds: List<String?>,
    val listsMessages: Boolean = true,
)

/** What reconciling one conversation card did, logged by count only. */
internal enum class CardContentOutcome(
    val logValue: String,
) {
    /** Every retained entry is still valid. */
    UNCHANGED("unchanged"),

    /** Rewritten silently with only its valid entries. */
    REBUILT("rebuilt"),

    /** Nothing valid remained, so the card was cancelled. */
    CANCELLED("cancelled"),

    /** No such card was shown. */
    ABSENT("absent"),

    /** The platform refused the read, write or cancel; reconciliation must run again. */
    FAILED("failed"),
}

/** Result of checking one conversation's message cards after an expiry sweep. */
internal data class PrunedCardsCheckResult(
    val failedTargets: Map<NotificationDismissalKey, FailedCardFallbackTarget> = emptyMap(),
    val observedTargets: Map<NotificationDismissalKey, FailedCardFallbackTarget> = emptyMap(),
    val trayUnreadable: Boolean = false,
) {
    /** Keys whose reconciliation failed on this pass. */
    val failedKeys: Set<NotificationDismissalKey> get() = failedTargets.keys

    /** Whether every checked message card was confirmed clean or rewritten. */
    val succeeded: Boolean get() = !trayUnreadable && failedTargets.isEmpty()
}

private data class ReconcileCardAttempt(
    val outcome: CardContentOutcome,
    val target: FailedCardFallbackTarget? = null,
    val needsRewrite: Boolean = false,
)

/** Payload keys a rewritten card drops so no removed entry's text can survive outside its MessagingStyle. */
private val REMOVED_CONTENT_EXTRAS =
    listOf(
        Notification.EXTRA_TEXT,
        Notification.EXTRA_BIG_TEXT,
        Notification.EXTRA_TEXT_LINES,
        Notification.EXTRA_SUMMARY_TEXT,
        Notification.EXTRA_MESSAGES,
        Notification.EXTRA_HISTORIC_MESSAGES,
        EXTRA_EXPANDED_SINGLE_MESSAGE_BODY,
    )

/** Removes invalid retained entries without changing the caller's message-validity policy. */
internal class ConversationNotificationContentReconciler(
    private val context: Context,
    private val publisher: NotificationCardPublisher,
    private val retirement: ConversationNotificationRetirement,
    private val interactions: NotificationInteractionFactory,
    private val postPacer: NotificationPostPacer = NotificationPostPacer.shared,
    private val sweepRewritePaceBudgetMillis: Long = SWEEP_REWRITE_PACE_BUDGET_MILLIS,
) {
    /**
     * Silently reconciles every deterministic card of one conversation with the messages that may still be shown
     * (#3323, #2065). Each retained entry carries its own message id and the time it was shown; an entry for which
     * [isEntryValid] fails is dropped. A card left with nothing is cancelled, and a card that lost only some entries
     * is rewritten from the live card with just the valid ones, silently and under its card lock, so a newer valid
     * sibling survives without a second alert. A reaction card quotes a target the card does not identify, so it is
     * cancelled when [cancelReactionCards] is set. Membership cards carry no message content and are left alone.
     * Returns whether every card was confirmed reconciled.
     */
    fun reconcileConversationContent(
        accountRef: String,
        groupIdHex: String,
        cancelReactionCards: Boolean,
        isEntryValid: (entryMessageIdHex: String?, shownAtMs: Long) -> Boolean,
    ): Boolean {
        if (accountRef.isBlank() || groupIdHex.isBlank()) return false
        val compat = NotificationManagerCompat.from(context)
        val outcomes =
            retirement.conversationDismissalKeys(accountRef, groupIdHex).associateWith { key ->
                when (key.id) {
                    LocalNotificationFormatter.GROUP_MEMBERSHIP_NOTIFICATION_ID -> CardContentOutcome.UNCHANGED
                    LocalNotificationFormatter.REACTION_NOTIFICATION_ID ->
                        if (cancelReactionCards) {
                            reconcileCardAttempt(compat, key) { _, _ -> false }.outcome
                        } else {
                            CardContentOutcome.UNCHANGED
                        }
                    else -> reconcileCardAttempt(compat, key, isEntryValid = isEntryValid).outcome
                }
            }
        notificationDebug {
            "reconciled group=${groupIdHex.take(RECONCILIATION_LOG_GROUP_LENGTH)} " +
                CardContentOutcome.entries.joinToString(" ") { outcome ->
                    "${outcome.logValue}=${outcomes.values.count { it == outcome }}"
                }
        }
        return outcomes.values.none { it == CardContentOutcome.FAILED }
    }

    /**
     * Drops the messages a sweep pruned from the conversation's cards that [listsMessages], keeping each one that
     * [mayShowMessage] confirms. A message without an id cannot be checked, so it stays only if it was shown, and its
     * card written, after [request]'s boundary. An accepted card the tray does not list is cancelled once
     * [cancelsUnlistedCard] agrees for its generation. Silent rewrites wait on [postPacer] and verify their payload
     * revision in the tray before reporting success. False means a card could not be read or written and may still
     * show pruned text.
     */
    suspend fun removePrunedMessages(
        request: ConversationDismissalRequest,
        cancelsUnlistedCard: (key: NotificationDismissalKey, generation: String) -> Boolean,
        mayShowMessage: (key: NotificationDismissalKey, messageIdHex: String) -> Boolean,
    ): PrunedCardsCheckResult {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.let(publisher::readActiveNotifications)
            ?: return PrunedCardsCheckResult(trayUnreadable = true)
        val compat = NotificationManagerCompat.from(context)
        val keys =
            retirement
                .conversationDismissalKeys(request.accountRef, request.groupIdHex)
                .filter { it.listsMessages && (request.onlyKeys == null || it in request.onlyKeys!!) }
        val failedTargets = linkedMapOf<NotificationDismissalKey, FailedCardFallbackTarget>()
        val observedTargets = linkedMapOf<NotificationDismissalKey, FailedCardFallbackTarget>()
        for (key in keys) {
            val predicate: (String?, Long) -> Boolean = { id, shownAtMs ->
                if (id != null) {
                    mayShowMessage(key, id)
                } else {
                    shownAtMs > request.cutoffMs &&
                        ConversationCardPostedRegistry.hasPostedAfter(key.tag, key.id, request.cutoffMs)
                }
            }
            var attempt =
                reconcileCardAttempt(
                    compat,
                    key,
                    cancelsUnlistedCard = { gen -> cancelsUnlistedCard(key, gen) },
                    sweepCancellation = true,
                    confirmInTray = true,
                    allowRewrite = false,
                    isEntryValid = predicate,
                )
            if (attempt.needsRewrite) {
                attempt =
                    if (postPacer.awaitSlotWithin(sweepRewritePaceBudgetMillis)) {
                        reconcileCardAttempt(
                            compat,
                            key,
                            cancelsUnlistedCard = { gen -> cancelsUnlistedCard(key, gen) },
                            sweepCancellation = true,
                            confirmInTray = true,
                            allowRewrite = true,
                            isEntryValid = predicate,
                        )
                    } else {
                        attempt.copy(outcome = CardContentOutcome.FAILED)
                    }
            }
            attempt.target?.let { observedTargets[key] = it }
            if (attempt.outcome == CardContentOutcome.FAILED) {
                failedTargets[key] =
                    attempt.target
                        ?: FailedCardFallbackTarget(null, null, System.currentTimeMillis(), unknownIdentity = true)
            }
        }
        return PrunedCardsCheckResult(failedTargets = failedTargets, observedTargets = observedTargets)
    }

    /**
     * Reconciles one card under its lock: unchanged, rewritten with its valid entries, or cancelled. An accepted card
     * the tray does not list yet is cancelled too, or reported as failed if [cancelsUnlistedCard] declines. When
     * [allowRewrite] is false, returns `needsRewrite = true` without pacing or writing so callers pace only rewrites.
     */
    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    private fun reconcileCardAttempt(
        compat: NotificationManagerCompat,
        key: NotificationDismissalKey,
        cancelsUnlistedCard: (generation: String) -> Boolean = { true },
        sweepCancellation: Boolean = false,
        confirmInTray: Boolean = false,
        allowRewrite: Boolean = true,
        isEntryValid: (entryMessageIdHex: String?, shownAtMs: Long) -> Boolean,
    ): ReconcileCardAttempt =
        // This label groups dismiss/reconcile test barriers only. Ordering uses the same tag/id lock;
        // a silent rewrite must not advance the dismissal generation of the entries it retains.
        ConversationCardPostSynchronizer.withLock(key.tag, key.id, ConversationCardOp.DISMISS_CANCEL) {
            val latestGeneration = ConversationCardPostedRegistry.latestGeneration(key.tag, key.id)
            val activeCards =
                context
                    .getSystemService(NotificationManager::class.java)
                    ?.let(publisher::readActiveNotifications)
            if (sweepCancellation && activeCards == null && latestGeneration == null) {
                return@withLock ReconcileCardAttempt(
                    CardContentOutcome.FAILED,
                    FailedCardFallbackTarget(null, null, System.currentTimeMillis(), unknownIdentity = true),
                )
            }
            val liveCard = activeCards?.firstOrNull { it.tag == key.tag && it.id == key.id }
            val target =
                FailedCardFallbackTarget(
                    generation = liveCard?.notification?.extras?.getString(EXTRA_GENERATION) ?: latestGeneration,
                    revision = liveCard?.notification?.extras?.getString(EXTRA_PAYLOAD_REVISION),
                    observedAtMs = liveCard?.let(::dismissalTime) ?: System.currentTimeMillis(),
                    latestGeneration = latestGeneration,
                )
            if (isUnverifiedLiveCard(liveCard, latestGeneration)) {
                // Android can omit an accepted post or expose an older sibling. Without the actual latest payload
                // there is no safe way to reconstruct its content: cancel rather than overwrite or report ABSENT.
                val waits = latestGeneration != null && !cancelsUnlistedCard(latestGeneration)
                if (waits) return@withLock ReconcileCardAttempt(CardContentOutcome.FAILED, target)
                val cancelled = cancelUnverifiedContentCard(compat, key, liveCard != null, sweepCancellation)
                return@withLock ReconcileCardAttempt(cancelled, target)
            }
            val live = requireNotNull(liveCard).notification
            val rawEntries = publisher.retainedEntryGroups(live)
            val entries =
                rawEntries.filter { entry ->
                    ConversationCardPostedRegistry.canCarryEntry(
                        key.tag,
                        key.id,
                        live.extras.getString(EXTRA_PAYLOAD_REVISION),
                        publisher.entryMessageId(entry),
                        allowStorageVerifiedPriorProcess = sweepCancellation,
                    )
                }
            val kept = entries.filter { isEntryValid(publisher.entryMessageId(it), it.first().timestamp) }
            try {
                when {
                    kept.size == rawEntries.size && rawEntries.isNotEmpty() ->
                        ReconcileCardAttempt(CardContentOutcome.UNCHANGED, target)
                    kept.isEmpty() || live.extras?.getBoolean(EXTRA_CONTENT_REDACTED) == true -> {
                        val outcome =
                            cancelUnverifiedContentCard(compat, key, platformHasCard = true, sweepCancellation)
                        ReconcileCardAttempt(outcome, target)
                    }
                    else ->
                        retireAndMaybeRewrite(compat, key, liveCard, kept, target, confirmInTray, allowRewrite)
                }
            } catch (expectedPlatformFailure: RuntimeException) {
                notificationDebug { "reconcile card failed type=${expectedPlatformFailure.javaClass.simpleName}" }
                ReconcileCardAttempt(CardContentOutcome.FAILED, target)
            }
        }

    /** Retires pruned entries from history carry before either deferring to pacing or rewriting [liveCard]. */
    @Suppress("LongParameterList")
    private fun retireAndMaybeRewrite(
        compat: NotificationManagerCompat,
        key: NotificationDismissalKey,
        liveCard: StatusBarNotification,
        kept: List<List<NotificationCompat.MessagingStyle.Message>>,
        target: FailedCardFallbackTarget,
        confirmInTray: Boolean,
        allowRewrite: Boolean,
    ): ReconcileCardAttempt {
        val live = liveCard.notification
        val retiredTarget =
            if (confirmInTray) {
                val retired =
                    ConversationCardPostedRegistry.retireDisallowedEntries(
                        key.tag,
                        key.id,
                        live.extras.getString(EXTRA_PAYLOAD_REVISION),
                        kept.mapNotNull(publisher::entryMessageId).toSet(),
                        live.extras.getString(EXTRA_GENERATION),
                        dismissalTime(liveCard),
                    )
                if (retired) target else target.copy(unknownIdentity = true)
            } else {
                target
            }
        if (!allowRewrite) {
            return ReconcileCardAttempt(CardContentOutcome.UNCHANGED, retiredTarget, needsRewrite = true)
        }
        val outcome = rewriteWithEntries(compat, key, live, kept, dismissalTime(liveCard), confirmInTray)
        return ReconcileCardAttempt(outcome, retiredTarget)
    }

    /** True when the tray omits the card or shows an older generation than this process last wrote. */
    private fun isUnverifiedLiveCard(
        liveCard: StatusBarNotification?,
        latestGeneration: String?,
    ): Boolean {
        val observed = liveCard?.notification?.extras?.getString(EXTRA_GENERATION)
        return liveCard == null || (latestGeneration != null && latestGeneration != observed)
    }

    /** Cancels an unobservable accepted card; absence is success only when this process has no accepted write. */
    private fun cancelUnverifiedContentCard(
        compat: NotificationManagerCompat,
        key: NotificationDismissalKey,
        platformHasCard: Boolean,
        sweepCancellation: Boolean = false,
    ): CardContentOutcome =
        try {
            synchronized(UserEventNotificationGroup.mutationLock) {
                val pending = ConversationCardPostedRegistry.prepareCancellation(key.tag, key.id, platformHasCard)
                if (pending) {
                    if (sweepCancellation) {
                        ConversationCardPostSynchronizer.markDismissed(key.tag, key.id, swept = true)
                    } else {
                        ConversationCardPostSynchronizer.markDismissed(key.tag, key.id)
                    }
                    publisher.cancelNotification(compat, key.tag, key.id)
                    ConversationCardPostedRegistry.clearPosted(key.tag, key.id)
                    retirement.revokeActionToken(key.tag)
                    CardContentOutcome.CANCELLED
                } else {
                    CardContentOutcome.ABSENT
                }
            }
        } catch (_: RuntimeException) {
            CardContentOutcome.FAILED
        }

    /**
     * Silently rewrites a live conversation card with only [kept] entries, so no removed entry's text, quote or
     * artwork survives anywhere in the payload. The newest kept entry becomes the card's stamped message; the
     * generation is unchanged, so the write lands only while that same card is still live. Copied actions are
     * removed when their newest-message target no longer matches the retained card. [recordedAtMs] preserves the
     * live card's dismissal age, so a cleanup captured before this silent rewrite can still remove it.
     */
    @Suppress("LongParameterList")
    private fun rewriteWithEntries(
        compat: NotificationManagerCompat,
        key: NotificationDismissalKey,
        live: Notification,
        kept: List<List<NotificationCompat.MessagingStyle.Message>>,
        recordedAtMs: Long,
        confirmInTray: Boolean = false,
    ): CardContentOutcome {
        val previous = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(live)
        val messages = kept.flatten()
        val user: Person = previous?.user ?: Person.Builder().setName("").build()
        val style =
            NotificationCompat
                .MessagingStyle(user)
                .setConversationTitle(previous?.conversationTitle)
                .setGroupConversation(previous?.isGroupConversation == true)
        messages.forEach { style.addMessage(copiedMessage(it, replacement = null)) }
        val builder = NotificationCompat.Builder(context, live)
        REMOVED_CONTENT_EXTRAS.forEach(builder.extras::remove)
        val newestKeptId = publisher.entryMessageId(kept.last())
        if (newestKeptId != conversationCardMessageIdHex(live)) {
            NotificationMarkReadNotice.clear(context, builder, live)
            builder.clearActions()
            LocalNotificationFormatter.conversationScopeOfCard(key.tag, key.id)?.let { (accountRef, groupIdHex) ->
                val target =
                    NotificationTarget(
                        accountRef = accountRef,
                        groupIdHex = groupIdHex,
                        messageIdHex = newestKeptId,
                        kind = NotificationTargetKind.MESSAGE,
                    )
                val acceptsDraft = key.id != LocalNotificationFormatter.REACTION_NOTIFICATION_ID
                builder.setContentIntent(
                    interactions.conversationPendingIntentForTarget(target, key.tag, acceptsDraft),
                )
            }
        }
        val rewritten =
            builder
                .setStyle(style)
                .setContentText(messages.last().text)
                .setTicker(null)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .addExtras(
                    Bundle().apply {
                        putString(
                            LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX,
                            newestKeptId,
                        )
                    },
                ).build()
        // Keep the accepted payload revision in the registry even if the tray snapshot lags or Android sheds the
        // update: stale snapshots must never carry removed entries forward, while sweep passes retry or cancel.
        val result =
            publisher.postNotificationSafely(
                compat,
                key.tag,
                key.id,
                rewritten,
                recordedAtMs = recordedAtMs,
                mustBeLive = true,
                allowPendingRewriteRetry = true,
            )
        val confirmed = result == NotificationCardWriteResult.WRITTEN && (!confirmInTray || confirmRewriteInTray(key))
        return if (confirmed) CardContentOutcome.REBUILT else CardContentOutcome.FAILED
    }

    /** Confirms that the tray now exposes the replacement payload revision written by [rewriteWithEntries]. */
    private fun confirmRewriteInTray(key: NotificationDismissalKey): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val after = publisher.readActiveNotifications(manager)?.firstOrNull { it.tag == key.tag && it.id == key.id }
        val revision = after?.notification?.extras?.getString(EXTRA_PAYLOAD_REVISION)
        return after != null && ConversationCardPostedRegistry.isCurrentPayload(key.tag, key.id, revision)
    }

    /** Lists the conversation cards this app currently shows, for bounded restart reconciliation. */
    internal fun activeConversationCards(): List<ActiveConversationCard> {
        val platform = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return publisher
            .readActiveNotifications(platform)
            .orEmpty()
            .mapNotNull { sbn ->
                val extras = sbn.notification.extras
                val isInvite = !extras?.getString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF).isNullOrBlank()
                val scope = LocalNotificationFormatter.conversationScopeOfCard(sbn.tag, sbn.id)
                scope?.takeUnless { isInvite }?.let { (accountRef, groupIdHex) ->
                    val entries = publisher.retainedEntryGroups(sbn.notification)
                    ActiveConversationCard(
                        accountRef = accountRef,
                        groupIdHex = groupIdHex,
                        messageIdHex = conversationCardMessageIdHex(sbn.notification),
                        isMessageCard = sbn.id == LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID,
                        isMentionCard = sbn.id == LocalNotificationFormatter.MENTION_NOTIFICATION_ID,
                        contentSinceMs = entries.flatten().minOfOrNull { it.timestamp } ?: sbn.notification.`when`,
                        entryMessageIds = entries.map(publisher::entryMessageId),
                        listsMessages = NotificationDismissalKey(sbn.tag.orEmpty(), sbn.id).listsMessages,
                    )
                }
            }
    }
}
