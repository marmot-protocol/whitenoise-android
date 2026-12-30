package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.EXTRA_GENERATION
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.dismissalTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

private const val CONVERSATION_DISMISSAL_MAX_ATTEMPTS = 3
private const val DISMISSAL_LOG_TAG_LENGTH = 16
private const val DISMISSAL_LOG_GROUP_LENGTH = 8

internal enum class ConversationCardDismissalOutcome {
    ABSENT,
    CANCELLED,
    FAILED,
    RESIDUAL,
}

/** Per-card diagnostics from one bounded conversation cancellation attempt. */
internal data class ConversationDismissalResult(
    val outcomes: Map<NotificationDismissalKey, ConversationCardDismissalOutcome>,
    val inspectionFailed: Boolean,
) {
    /** Whether every pre-existing target card is confirmed absent. */
    val complete: Boolean
        get() =
            !inspectionFailed &&
                outcomes.values.none {
                    it == ConversationCardDismissalOutcome.FAILED || it == ConversationCardDismissalOutcome.RESIDUAL
                }
}

/** Exact card identity that failed sweep reconciliation so targeted fallback spares any newer clean replacement. */
internal data class FailedCardFallbackTarget(
    val generation: String?,
    val revision: String?,
    val observedAtMs: Long,
    val unknownIdentity: Boolean = false,
    val latestGeneration: String? = null,
) {
    /** Whether reconciliation observed at least one concrete app-side generation for this card. */
    val hasObservedGeneration: Boolean get() = generation != null || latestGeneration != null

    /** Whether [id] matches either observed generation recorded when reconciliation failed. */
    private fun matchesObservedGeneration(id: String): Boolean = id == generation || id == latestGeneration

    /**
     * Whether [live] (or an unlisted [currentLatestGeneration]) still represents the failed card rather than a newer
     * clean replacement posted after reconciliation gave up.
     */
    fun matches(
        live: StatusBarNotification?,
        currentLatestGeneration: String?,
    ): Boolean {
        if (unknownIdentity) {
            return hasObservedGeneration || currentLatestGeneration == null
        }
        if (currentLatestGeneration != null && !matchesObservedGeneration(currentLatestGeneration)) return false
        if (live == null) return true
        val liveGen = live.notification.extras?.getString(EXTRA_GENERATION)
        val liveRev = live.notification.extras?.getString(EXTRA_PAYLOAD_REVISION)
        return when {
            // A contact rename or silent rewrite keeps generation; a genuinely new message always stamps a new one.
            hasObservedGeneration && liveGen != null -> matchesObservedGeneration(liveGen)
            !hasObservedGeneration && (liveGen != null || liveRev != null) -> false
            else -> dismissalTime(live) <= observedAtMs
        }
    }

    /** Convenience check against [ConversationCardPostedRegistry] for [key]. */
    fun matchesKey(
        key: NotificationDismissalKey,
        live: StatusBarNotification?,
    ): Boolean = matches(live, ConversationCardPostedRegistry.latestGeneration(key.tag, key.id))
}

/**
 * Opening-time boundary used to keep queued cleanup from consuming later notifications. [sparesMessageCards] leaves
 * the cards that [listsMessages] to a caller that checks their messages one by one.
 */
internal data class ConversationDismissalRequest(
    val accountRef: String,
    val groupIdHex: String,
    val cutoffMs: Long,
    val sparesMessageCards: Boolean = false,
    val onlyKeyTargets: Map<NotificationDismissalKey, FailedCardFallbackTarget>? = null,
) {
    /** Targeted card keys when fallback is scoped to specific failed cards, or null for the whole conversation. */
    val onlyKeys: Set<NotificationDismissalKey>? get() = onlyKeyTargets?.keys

    /** Whether [sbn] is still a residual card covered by this dismissal request. */
    fun matchesResidual(
        sbn: StatusBarNotification,
        deterministicKeys: List<NotificationDismissalKey>,
        matchesInvite: () -> Boolean,
    ): Boolean {
        val key = NotificationDismissalKey(sbn.tag.orEmpty(), sbn.id)
        val matchesCard = key in deterministicKeys || (onlyKeys == null && matchesInvite())
        val target = onlyKeyTargets?.get(key)
        val matchesTarget = target?.matchesKey(key, sbn) ?: true
        val effectiveCutoffMs =
            if (target?.unknownIdentity == true && !target.hasObservedGeneration) {
                minOf(cutoffMs, target.observedAtMs)
            } else {
                cutoffMs
            }
        val withinCutoff = target?.hasObservedGeneration == true || dismissalTime(sbn) <= effectiveCutoffMs
        return withinCutoff && matchesCard && matchesTarget
    }
}

/**
 * Whether this conversation card lists messages it can name. A reaction card quotes a message it does not name, and a
 * membership card shows none.
 */
internal val NotificationDismissalKey.listsMessages: Boolean
    get() =
        id != LocalNotificationFormatter.REACTION_NOTIFICATION_ID &&
            id != LocalNotificationFormatter.GROUP_MEMBERSHIP_NOTIFICATION_ID

/**
 * Invalidates and cancels existing cards through their shared tag/id synchronization.
 * Keeping the related cleanup operations together avoids another synchronization owner.
 */
@Suppress("TooManyFunctions")
internal class ConversationNotificationRetirement(
    private val context: Context,
    private val publisher: NotificationCardPublisher,
    private val tapTokens: NotificationTapTokens,
    private val nowMillis: () -> Long,
    private val dismissalRetryDelay: suspend () -> Unit,
    private val activeNotificationsProvider: (NotificationManager) -> Array<StatusBarNotification>,
) {
    /**
     * Invalidates in-flight cards and captures the exact opening-time cleanup boundary. A sweep of expired messages
     * passes false for [endsWaits]: a message still waiting to be posted is normally unread, and a sweep prunes only
     * read ones. The next read of a waiting message finds out if this one was pruned. Pass false for [checkedBySweep]
     * when no message-checking pass follows, so in-flight writes are cancelled instead of retained.
     */
    internal fun captureConversationDismissal(
        accountRef: String,
        groupIdHex: String,
        endsWaits: Boolean = true,
        checkedBySweep: Boolean = !endsWaits,
    ): ConversationDismissalRequest? {
        if (accountRef.isBlank() || groupIdHex.isBlank()) return null
        val scope = ConversationCardScope(accountRef, groupIdHex)
        ConversationCardPostSynchronizer.markConversationDismissed(scope, endsWaits, checkedBySweep)
        return ConversationDismissalRequest(accountRef, groupIdHex, nowMillis())
    }

    /** Captures and clears every opening-time card for one conversation. */
    suspend fun dismissConversationMessages(
        accountRef: String,
        groupIdHex: String,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        shouldContinue: () -> Boolean = { true },
    ): Boolean {
        val request = captureConversationDismissal(accountRef, groupIdHex) ?: return false
        return dismissConversationMessages(request, dispatcher, shouldContinue)
    }

    /** Clears one captured opening boundary while its navigation owner remains current. */
    internal suspend fun dismissConversationMessages(
        request: ConversationDismissalRequest,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        shouldContinue: () -> Boolean = { true },
    ): Boolean =
        withContext(dispatcher) {
            if (!shouldContinue()) return@withContext false
            var result = dismissConversationMessagesOnce(request)
            var attempts = 1
            var retryOwned = shouldContinue()
            while (!result.complete && attempts < CONVERSATION_DISMISSAL_MAX_ATTEMPTS && retryOwned) {
                dismissalRetryDelay()
                currentCoroutineContext().ensureActive()
                retryOwned = shouldContinue()
                if (retryOwned) {
                    result = dismissConversationMessagesOnce(request)
                    attempts += 1
                }
            }
            logConversationDismissal(request.groupIdHex, attempts, result)
            result.complete
        }

    /**
     * Runs one synchronous cancellation pass for callers that already own an off-main lane. UI route
     * cleanup uses [dismissConversationMessages] so it can retry on its dedicated dispatcher.
     */
    fun dismissConversationMessagesImmediately(
        accountRef: String,
        groupIdHex: String,
    ): Boolean {
        val request = captureConversationDismissal(accountRef, groupIdHex) ?: return false
        val result = dismissConversationMessagesOnce(request)
        logConversationDismissal(groupIdHex, attempts = 1, result)
        return result.complete
    }

    /** Cancels [update]'s card only while it still shows that same newest message, keeping newer siblings. */
    internal fun cancelNotificationUpdateCardIfCurrent(update: NotificationUpdateFfi) {
        val messageIdHex = update.messageIdHex?.takeIf(String::isNotBlank) ?: return
        val key = LocalNotificationFormatter.notificationDismissalKey(update)
        cancelConversationCardIfSameGeneration(key.tag, key.id, messageIdHex)
    }

    /** Runs one cancellation and verification pass without invalidating genuinely later registrations. */
    private fun dismissConversationMessagesOnce(request: ConversationDismissalRequest): ConversationDismissalResult {
        val (accountRef, groupIdHex, cutoffMs) = request
        val platform = context.getSystemService(NotificationManager::class.java)
        val compat = NotificationManagerCompat.from(context)
        val initial = platform?.let(publisher::readActiveNotifications)
        var inspectionFailed = platform == null
        val outcomes = linkedMapOf<NotificationDismissalKey, ConversationCardDismissalOutcome>()
        val deterministicKeys =
            conversationDismissalKeys(accountRef, groupIdHex)
                .filter { key ->
                    val targeted = request.onlyKeys
                    if (targeted != null) key in targeted else !(request.sparesMessageCards && key.listsMessages)
                }
        deterministicKeys.forEach { key ->
            outcomes[key] =
                dismissDeterministicCard(platform, compat, key, initial, cutoffMs, request.onlyKeyTargets?.get(key))
        }
        if (request.onlyKeys == null) {
            initial
                ?.asSequence()
                ?.filter { dismissalTime(it) <= cutoffMs && it.matchesInvite(accountRef, groupIdHex) }
                ?.forEach { invite ->
                    val key = NotificationDismissalKey(invite.tag.orEmpty(), invite.id)
                    outcomes[key] = dismissInviteCard(platform, compat, invite, accountRef, groupIdHex, cutoffMs)
                }
        }
        val remaining = platform?.let(publisher::readActiveNotifications)
        if (remaining == null) {
            inspectionFailed = true
        } else {
            remaining
                .asSequence()
                .filter { sbn ->
                    request.matchesResidual(sbn, deterministicKeys) { sbn.matchesInvite(accountRef, groupIdHex) }
                }.forEach {
                    val key = NotificationDismissalKey(it.tag.orEmpty(), it.id)
                    if (outcomes[key] != ConversationCardDismissalOutcome.FAILED) {
                        outcomes[key] = ConversationCardDismissalOutcome.RESIDUAL
                    }
                }
        }
        return ConversationDismissalResult(outcomes, inspectionFailed)
    }

    /** Cancels one deterministic card while isolating platform failures from sibling keys. */
    @Suppress("LongParameterList", "ReturnCount")
    private fun dismissDeterministicCard(
        platform: NotificationManager?,
        manager: NotificationManagerCompat,
        key: NotificationDismissalKey,
        active: Array<StatusBarNotification>?,
        cutoffMs: Long,
        target: FailedCardFallbackTarget? = null,
    ): ConversationCardDismissalOutcome =
        ConversationCardPostSynchronizer.withLock(key.tag, key.id, ConversationCardOp.DISMISS_CANCEL) {
            if (target != null) {
                val live = platform?.let { publisher.activeNotification(it, key.tag, key.id) }
                if (!target.matchesKey(key, live)) return@withLock ConversationCardDismissalOutcome.ABSENT
                if (target.hasObservedGeneration) {
                    ConversationCardPostedRegistry.clearPosted(key.tag, key.id)
                    return@withLock cancelDeterministicCard(manager, key)
                }
            }
            val effectiveCutoffMs =
                if (target?.unknownIdentity == true && !target.hasObservedGeneration) {
                    minOf(cutoffMs, target.observedAtMs)
                } else {
                    cutoffMs
                }
            val writtenByApp = ConversationCardPostedRegistry.clearPosted(key.tag, key.id, effectiveCutoffMs)
            // The tray snapshot predates this lock. A newer accepted app write under the same key replaced the
            // listed card after the cutoff, so the stale listing must not cancel it (#3711).
            if (!writtenByApp && ConversationCardPostedRegistry.hasPostedAfter(key.tag, key.id, effectiveCutoffMs)) {
                return@withLock ConversationCardDismissalOutcome.ABSENT
            }
            val listed =
                active?.any { it.tag == key.tag && it.id == key.id && dismissalTime(it) <= effectiveCutoffMs } == true
            if (active != null && !writtenByApp && !listed) return@withLock ConversationCardDismissalOutcome.ABSENT
            cancelDeterministicCard(manager, key)
        }

    /** Cancels one deterministic notification and revokes its tap token without re-checking cutoffs. */
    private fun cancelDeterministicCard(
        manager: NotificationManagerCompat,
        key: NotificationDismissalKey,
    ): ConversationCardDismissalOutcome =
        try {
            publisher.cancelNotification(manager, key.tag, key.id)
            tapTokens.removeAction(key.tag)
            ConversationCardDismissalOutcome.CANCELLED
        } catch (expectedPlatformFailure: RuntimeException) {
            notificationDebug {
                "dismiss cancel failed tag=${key.tag.take(DISMISSAL_LOG_TAG_LENGTH)} " +
                    "type=${expectedPlatformFailure.javaClass.simpleName}"
            }
            ConversationCardDismissalOutcome.FAILED
        }

    @Suppress("LongParameterList")
    /** Re-reads an opaque invite under its card lock before cancelling the opening-time generation. */
    private fun dismissInviteCard(
        platform: NotificationManager,
        compat: NotificationManagerCompat,
        invite: StatusBarNotification,
        accountRef: String,
        groupIdHex: String,
        cutoffMs: Long,
    ): ConversationCardDismissalOutcome {
        val tag = invite.tag.orEmpty()
        return ConversationCardPostSynchronizer.withLock(tag, invite.id, ConversationCardOp.DISMISS_CANCEL) {
            val live =
                publisher.activeNotification(platform, invite.tag, invite.id)
                    ?: return@withLock ConversationCardDismissalOutcome.ABSENT
            if (dismissalTime(live) > cutoffMs || !live.matchesInvite(accountRef, groupIdHex)) {
                return@withLock ConversationCardDismissalOutcome.ABSENT
            }
            try {
                publisher.cancelNotification(compat, tag, live.id)
                ConversationCardPostedRegistry.clearPosted(tag, live.id)
                live.tag?.takeIf(String::isNotBlank)?.let(tapTokens::remove)
                ConversationCardDismissalOutcome.CANCELLED
            } catch (expectedPlatformFailure: RuntimeException) {
                notificationDebug { "invite dismiss failed type=${expectedPlatformFailure.javaClass.simpleName}" }
                ConversationCardDismissalOutcome.FAILED
            }
        }
    }

    /** Produces all deterministic cards owned by one account-scoped conversation. */
    fun conversationDismissalKeys(
        accountRef: String,
        groupIdHex: String,
    ): List<NotificationDismissalKey> =
        listOf(
            LocalNotificationFormatter.conversationDismissalKey(accountRef, groupIdHex),
            LocalNotificationFormatter.reactionDismissalKey(accountRef, groupIdHex),
            LocalNotificationFormatter.mentionDismissalKey(accountRef, groupIdHex),
            LocalNotificationFormatter.agentActivityDismissalKey(accountRef, groupIdHex),
            LocalNotificationFormatter.groupMembershipDismissalKey(accountRef, groupIdHex),
        )

    /** Emits privacy-safe convergence diagnostics without notification text or full identifiers. */
    private fun logConversationDismissal(
        groupIdHex: String,
        attempts: Int,
        result: ConversationDismissalResult,
    ) {
        val failed = result.outcomes.values.count { it == ConversationCardDismissalOutcome.FAILED }
        val residual = result.outcomes.values.count { it == ConversationCardDismissalOutcome.RESIDUAL }
        notificationDebug {
            "dismissed group=${groupIdHex.take(DISMISSAL_LOG_GROUP_LENGTH)} attempts=$attempts failed=$failed " +
                "residual=$residual inspectionFailed=${result.inspectionFailed}"
        }
    }

    // Replying / marking read owns the acted-on card, so cancel it before taking the sibling snapshot.
    // Both action paths share this operation so their ordering and newer-sibling preservation cannot drift.
    @Suppress("LongParameterList")
    fun dismissActionNotificationAndOlderSiblings(
        notificationTag: String,
        notificationId: Int,
        actedMessageIdHex: String?,
        accountRef: String,
        groupIdHex: String,
        sinceMs: Long,
    ): Boolean {
        cancelConversationCardIfSameGeneration(notificationTag, notificationId, actedMessageIdHex)
        return dismissConversationSiblingCardsNotNewerThan(accountRef, groupIdHex, sinceMs)
    }

    /**
     * Clears reaction, mention, agent, and invite sibling cards not newer than [sinceMs]. Cards (re)posted
     * after [sinceMs] landed during the action window and are genuinely new, so they must survive.
     * Early exits preserve the existing best-effort sibling cleanup semantics.
     */
    @Suppress("ReturnCount")
    fun dismissConversationSiblingCardsNotNewerThan(
        accountRef: String,
        groupIdHex: String,
        sinceMs: Long,
    ): Boolean {
        if (accountRef.isBlank() || groupIdHex.isBlank()) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val compat = NotificationManagerCompat.from(context)
        listOf(
            LocalNotificationFormatter.reactionDismissalKey(accountRef, groupIdHex),
            LocalNotificationFormatter.mentionDismissalKey(accountRef, groupIdHex),
            LocalNotificationFormatter.agentActivityDismissalKey(accountRef, groupIdHex),
        ).forEach { key -> cancelSynchronizedNotNewerThan(manager, compat, key.tag, key.id, sinceMs) }
        val active = runCatching { activeNotificationsProvider(manager) }.getOrNull().orEmpty()
        active
            .filter { dismissalTime(it) <= sinceMs && it.matchesInvite(accountRef, groupIdHex) }
            .forEach { sbn ->
                val tag = sbn.tag.orEmpty()
                ConversationCardPostSynchronizer.withLock(tag, sbn.id, ConversationCardOp.DISMISS_CANCEL) {
                    val live = publisher.activeNotification(manager, sbn.tag, sbn.id) ?: return@withLock
                    if (dismissalTime(live) <= sinceMs && live.matchesInvite(accountRef, groupIdHex)) {
                        publisher.cancelNotification(compat, live.tag.orEmpty(), live.id)
                        live.tag?.takeIf(String::isNotBlank)?.let(tapTokens::remove)
                    }
                }
            }
        return true
    }

    /** Revokes action tokens for a notification card cancelled by content reconciliation. */
    internal fun revokeActionToken(notificationTag: String) {
        tapTokens.removeAction(notificationTag)
    }

    /**
     * Cancels one card under its lock. With [onlyIfLive] the platform cancel is skipped for a card that is
     * neither on screen nor written by this process since its last cancel, both checked inside the lock so a
     * post that lands first is still removed even before the platform lists it; the dismissal generation
     * advances either way so an in-flight post for the key cannot resurrect it afterwards.
     */
    fun cancelSynchronized(
        manager: NotificationManagerCompat,
        tag: String,
        id: Int,
        onlyIfLive: Boolean = false,
    ) {
        ConversationCardPostSynchronizer.withLock(tag, id, ConversationCardOp.DISMISS_CANCEL) {
            ConversationCardPostSynchronizer.markDismissed(tag, id)
            val writtenByApp = ConversationCardPostedRegistry.clearPosted(tag, id)
            if (!onlyIfLive || writtenByApp || cardIsLive(tag, id)) {
                publisher.cancelNotification(manager, tag, id)
                tapTokens.removeAction(tag)
            }
        }
    }

    /** Whether the platform currently shows this card; a failed read counts as live so the cancel still goes out. */
    private fun cardIsLive(
        tag: String,
        id: Int,
    ): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return true
        return try {
            activeNotificationsProvider(manager).any { it.tag == tag && it.id == id }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            true
        }
    }

    private fun cancelSynchronizedNotNewerThan(
        manager: NotificationManager,
        compat: NotificationManagerCompat,
        tag: String,
        id: Int,
        sinceMs: Long,
    ) {
        ConversationCardPostSynchronizer.withLock(tag, id, ConversationCardOp.DISMISS_CANCEL) {
            val live = publisher.activeNotification(manager, tag, id) ?: return@withLock
            if (dismissalTime(live) <= sinceMs) {
                ConversationCardPostedRegistry.clearPosted(tag, id)
                publisher.cancelNotification(compat, tag, id)
                tapTokens.removeAction(tag)
            }
        }
    }

    internal fun isGroupInviteNotificationActive(update: NotificationUpdateFfi): Boolean =
        update.trigger == NotificationTriggerFfi.GROUP_INVITE &&
            context.getSystemService(NotificationManager::class.java)?.let { manager ->
                publisher
                    .activeNotification(
                        manager,
                        update.notificationKey,
                        LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID,
                    )?.matchesInvite(update.accountRef, update.groupIdHex) == true
            } == true

    internal fun isNotificationUpdateCurrentForEnrichment(update: NotificationUpdateFfi): Boolean {
        val expectedMessageIdHex = update.messageIdHex?.takeIf(String::isNotBlank)
        return when {
            update.trigger == NotificationTriggerFfi.GROUP_INVITE -> isGroupInviteNotificationActive(update)
            expectedMessageIdHex == null -> false
            else -> {
                val key = LocalNotificationFormatter.notificationDismissalKey(update)
                publisher.conversationCardMessageIdHex(key.tag, key.id) == expectedMessageIdHex
            }
        }
    }

    fun cancel(
        notificationTag: String,
        notificationId: Int,
    ) {
        cancelSynchronized(NotificationManagerCompat.from(context), notificationTag, notificationId)
        notificationDebug { "cancelled tag=${notificationTag.take(DISMISSAL_LOG_TAG_LENGTH)} id=$notificationId" }
    }

    internal fun cancelRepliedConversationCardIfSameGeneration(
        notificationTag: String,
        notificationId: Int,
        repliedMessageIdHex: String?,
    ) = cancelConversationCardIfSameGeneration(notificationTag, notificationId, repliedMessageIdHex)

    /** Cancels a conversation card and revokes its action token only when the live card matches [actedMessageIdHex]. */
    internal fun cancelConversationCardIfSameGeneration(
        notificationTag: String,
        notificationId: Int,
        actedMessageIdHex: String?,
    ) {
        ConversationCardPostSynchronizer.withLock(
            notificationTag,
            notificationId,
            ConversationCardOp.CANCEL_IF_SAME_GENERATION,
        ) {
            val liveCardMessageIdHex = publisher.conversationCardMessageIdHex(notificationTag, notificationId)
            ConversationCardPostSynchronizer.awaitTestBarrier(
                ConversationCardOp.CANCEL_IF_SAME_GENERATION,
                ConversationCardBarrier.AFTER_READ,
                notificationTag,
                notificationId,
            )
            if (shouldCancelRepliedConversationCard(actedMessageIdHex, liveCardMessageIdHex)) {
                ConversationCardPostedRegistry.clearPosted(notificationTag, notificationId)
                publisher.cancelNotification(NotificationManagerCompat.from(context), notificationTag, notificationId)
                tapTokens.removeAction(notificationTag)
                notificationDebug {
                    "cancelled tag=${notificationTag.take(DISMISSAL_LOG_TAG_LENGTH)} id=$notificationId"
                }
            }
        }
    }
}
