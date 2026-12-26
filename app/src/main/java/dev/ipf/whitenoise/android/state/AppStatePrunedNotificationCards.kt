package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.ConversationDismissalRequest
import dev.ipf.whitenoise.android.notifications.FailedCardFallbackTarget
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import dev.ipf.whitenoise.android.notifications.PrunedCardsCheckResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val PRUNED_CARD_PASSES = 3
private const val MAX_PRUNED_CARD_TOTAL_PASSES = 6
private const val PRUNED_CARD_RETRY_MILLIS = 250L
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Takes the messages a sweep pruned off the conversation's cards (#333). MDK reports how many it pruned, not which, so
 * every message on a card is looked up: a stored one stays, silently, until its deadline on [clockMillis], the sweep's
 * clock, and any other leaves. MDK keeps an expired message until it is read, so being stored is not enough. Reaction,
 * membership and invite cards name no message to look up and are cancelled up to [request]'s boundary. If the message
 * cards cannot be checked, they are cancelled the same way, because they may still show expired text.
 */
internal suspend fun WhiteNoiseAppState.removePrunedNotificationContent(
    request: ConversationDismissalRequest,
    clockMillis: () -> Long = System::currentTimeMillis,
) {
    dismissCardsAfterSweep(request.copy(sparesMessageCards = true))
    val initialResult =
        runCatchingCancellable { removePrunedMessages(request, clockMillis) }
            .getOrDefault(PrunedCardsCheckResult(trayUnreadable = true))
    if (initialResult.succeeded) return
    val result = recheckLaterAcceptedPostsOnUnknownTargets(request, initialResult, clockMillis)
    if (result.succeeded) return
    val fallback =
        if (!result.trayUnreadable && result.failedTargets.isNotEmpty()) {
            // Tie targeted fallback to the exact card generations/revisions that failed so a clean newer replacement
            // posted after reconciliation gave up is spared under the card lock.
            request.copy(cutoffMs = System.currentTimeMillis(), onlyKeyTargets = result.failedTargets)
        } else {
            // When the tray itself could not be read, a card written while the sweep ran may still show pruned text.
            localNotificationPresenter.retirement
                .captureConversationDismissal(
                    request.accountRef,
                    request.groupIdHex,
                    endsWaits = false,
                    checkedBySweep = false,
                ) ?: request
        }
    dismissCardsAfterSweep(fallback)
}

/**
 * When a locked tray read failed with no tracked card identity and this process accepted a new post before fallback,
 * rechecks that key once before cancelling so a clean first post survives while any carried expired text is stripped.
 */
private suspend fun WhiteNoiseAppState.recheckLaterAcceptedPostsOnUnknownTargets(
    request: ConversationDismissalRequest,
    initialResult: PrunedCardsCheckResult,
    clockMillis: () -> Long,
): PrunedCardsCheckResult {
    if (initialResult.trayUnreadable || initialResult.failedTargets.isEmpty()) return initialResult
    val recheckTargets =
        initialResult.failedTargets.filter { (key, target) ->
            target.unknownIdentity &&
                !target.hasObservedGeneration &&
                ConversationCardPostedRegistry.latestGeneration(key.tag, key.id) != null
        }
    if (recheckTargets.isEmpty()) return initialResult
    val recheck =
        runCatchingCancellable { removePrunedMessages(request.copy(onlyKeyTargets = recheckTargets), clockMillis) }
            .getOrDefault(PrunedCardsCheckResult(trayUnreadable = true))
    if (recheck.trayUnreadable) return recheck
    val remaining = LinkedHashMap(initialResult.failedTargets)
    recheckTargets.keys.forEach(remaining::remove)
    remaining.putAll(recheck.failedTargets)
    val observed = LinkedHashMap(initialResult.observedTargets).apply { putAll(recheck.observedTargets) }
    return PrunedCardsCheckResult(failedTargets = remaining, observedTargets = observed)
}

/** Cancels the cards [request] covers, logging a failure instead of stopping the sweep's remaining cleanup. */
private suspend fun WhiteNoiseAppState.dismissCardsAfterSweep(request: ConversationDismissalRequest) {
    runCatchingCancellable {
        localNotificationPresenter.dismissConversationMessages(request, notificationCardCancellationDispatcher)
    }.onFailure {
        appStateDebug { "notification dismiss failed after an expiry sweep" }
    }
}

/**
 * Looks up the messages on the conversation's cards and drops the expired ones and those MDK no longer stores. Each
 * unreadable row and each card the tray does not list yet gets [PRUNED_CARD_PASSES] passes of its own before it leaves,
 * so a message posted during a late pass is still looked up. Only such a post adds a pass. Returns whether every card
 * was checked, keeping unresolved card keys separate from verified sibling cards.
 */
private suspend fun WhiteNoiseAppState.removePrunedMessages(
    request: ConversationDismissalRequest,
    clockMillis: () -> Long,
): PrunedCardsCheckResult =
    withContext(notificationCardCancellationDispatcher) {
        val shownUntilSeconds = HashMap<String, ULong>()
        val rowReads = HashMap<String, Int>()
        val unlistedPasses = HashMap<String, Int>()
        var failedReconcilePasses = 0
        var pass = 0
        var lastResult = PrunedCardsCheckResult(trayUnreadable = true)
        var waitingKeys = emptySet<NotificationDismissalKey>()
        while (pass < MAX_PRUNED_CARD_TOTAL_PASSES) {
            if (pass++ > 0) delay(PRUNED_CARD_RETRY_MILLIS)
            readPendingCardMessages(request, shownUntilSeconds, rowReads)
            val nowSeconds = (clockMillis() / MILLIS_PER_SECOND).toULong()
            val outcome = reconcilePrunedCardsPass(request, nowSeconds, shownUntilSeconds, rowReads, unlistedPasses)
            lastResult = outcome.result
            waitingKeys = outcome.waitingKeys
            val waits = waitingKeys.isNotEmpty()
            if (!waits && !lastResult.succeeded) failedReconcilePasses += 1
            if (!waits && (lastResult.succeeded || failedReconcilePasses >= PRUNED_CARD_PASSES)) break
        }
        if (lastResult.trayUnreadable || waitingKeys.isEmpty()) {
            lastResult
        } else {
            val merged = LinkedHashMap(lastResult.failedTargets)
            waitingKeys.forEach { key ->
                merged.putIfAbsent(
                    key,
                    lastResult.observedTargets[key]
                        ?: FailedCardFallbackTarget(null, null, System.currentTimeMillis(), unknownIdentity = true),
                )
            }
            PrunedCardsCheckResult(failedTargets = merged, observedTargets = lastResult.observedTargets)
        }
    }

private data class PrunedCardPassOutcome(
    val result: PrunedCardsCheckResult,
    val waitingKeys: Set<NotificationDismissalKey>,
)

/** Runs one reconciliation pass over the conversation's cards and reports which keys still need another retry pass. */
private suspend fun WhiteNoiseAppState.reconcilePrunedCardsPass(
    request: ConversationDismissalRequest,
    nowSeconds: ULong,
    shownUntilSeconds: Map<String, ULong>,
    rowReads: Map<String, Int>,
    unlistedPasses: MutableMap<String, Int>,
): PrunedCardPassOutcome {
    val waitingKeys = linkedSetOf<NotificationDismissalKey>()
    val result =
        localNotificationPresenter.reconciler.removePrunedMessages(
            request,
            cancelsUnlistedCard = { key, generation ->
                val isOutOfPasses = unlistedPasses.merge(generation, 1, Int::plus)!! >= PRUNED_CARD_PASSES
                if (!isOutOfPasses) waitingKeys += key
                isOutOfPasses
            },
        ) { key, messageIdHex ->
            if (notificationContentInvalidations.isRemoved(request.accountRef, request.groupIdHex, messageIdHex)) {
                return@removePrunedMessages false
            }
            shownUntilSeconds[messageIdHex]?.let { it > nowSeconds } ?: run {
                val isReadAgain = (rowReads[messageIdHex] ?: 0) < PRUNED_CARD_PASSES
                if (isReadAgain) waitingKeys += key
                isReadAgain
            }
        }
    return PrunedCardPassOutcome(result, waitingKeys)
}

/** Reads every unresolved message id on the conversation's message cards that still has read attempts left. */
private suspend fun WhiteNoiseAppState.readPendingCardMessages(
    request: ConversationDismissalRequest,
    shownUntilSeconds: MutableMap<String, ULong>,
    rowReads: MutableMap<String, Int>,
) {
    cardMessageIds(request)
        .filter { it !in shownUntilSeconds && (rowReads[it] ?: 0) < PRUNED_CARD_PASSES }
        .forEach { messageIdHex ->
            rowReads.merge(messageIdHex, 1, Int::plus)
            messageShownUntil(request, messageIdHex)?.let { shownUntilSeconds[messageIdHex] = it }
        }
}

/** The ids of the messages the conversation's cards show now, including a card an earlier process posted. */
private suspend fun WhiteNoiseAppState.cardMessageIds(request: ConversationDismissalRequest): Set<String> =
    withContext(notificationCardCancellationDispatcher) {
        localNotificationPresenter
            .activeConversationCards()
            .filter {
                it.listsMessages &&
                    it.accountRef == request.accountRef &&
                    it.groupIdHex.equals(request.groupIdHex, true)
            }.flatMapTo(mutableSetOf()) { it.entryMessageIds.filterNotNull() }
    }

/**
 * The Unix second from which a card may no longer show the message: 0 if MDK no longer stores it, the maximum if MDK
 * gave it no deadline, or null when its row cannot be read. MDK never expires a message without a deadline: its timer
 * was off, its duration is too long to add up, or no timer is known for it.
 */
private suspend fun WhiteNoiseAppState.messageShownUntil(
    request: ConversationDismissalRequest,
    messageIdHex: String,
): ULong? {
    val read =
        runCatchingCancellable {
            marmotIo { lookupTimelineRowById(request.accountRef, request.groupIdHex, messageIdHex) }
        }
    if (read.isFailure) return null
    return when (val lookup = read.getOrNull()) {
        is TimelineRowLookup.Found ->
            if (lookup.row.deleted) {
                0uL
            } else {
                lookup.row.retentionExpiresAt?.takeIf { it > 0uL } ?: ULong.MAX_VALUE
            }
        TimelineRowLookup.Absent -> 0uL
        TimelineRowLookup.Ambiguous, null -> null
    }
}
