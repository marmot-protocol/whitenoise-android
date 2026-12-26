package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.ConversationDismissalRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val PRUNED_CARD_PASSES = 3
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
    val checked = runCatchingCancellable { removePrunedMessages(request, clockMillis) }.getOrDefault(false)
    if (checked) return
    // A card written while the sweep ran can be newer than the boundary and still show pruned text, so take a new one.
    val now =
        localNotificationPresenter.retirement
            .captureConversationDismissal(
                request.accountRef,
                request.groupIdHex,
                endsWaits = false,
                checkedBySweep = false,
            )
    dismissCardsAfterSweep(now ?: request)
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
 * was checked.
 */
private suspend fun WhiteNoiseAppState.removePrunedMessages(
    request: ConversationDismissalRequest,
    clockMillis: () -> Long,
): Boolean {
    val shownUntilSeconds = HashMap<String, ULong>()
    val rowReads = HashMap<String, Int>()
    val unlistedPasses = HashMap<String, Int>()
    var pass = 0
    while (true) {
        if (pass++ > 0) delay(PRUNED_CARD_RETRY_MILLIS)
        readPendingCardMessages(request, shownUntilSeconds, rowReads)
        var waits = false
        val checked =
            withContext(notificationCardCancellationDispatcher) {
                val nowSeconds = (clockMillis() / MILLIS_PER_SECOND).toULong()
                localNotificationPresenter.reconciler.removePrunedMessages(
                    request,
                    cancelsUnlistedCard = { generation ->
                        val isOutOfPasses = unlistedPasses.merge(generation, 1, Int::plus)!! >= PRUNED_CARD_PASSES
                        if (!isOutOfPasses) waits = true
                        isOutOfPasses
                    },
                ) { messageIdHex ->
                    shownUntilSeconds[messageIdHex]?.let { it > nowSeconds } ?: run {
                        val isReadAgain = (rowReads[messageIdHex] ?: 0) < PRUNED_CARD_PASSES
                        if (isReadAgain) waits = true
                        isReadAgain
                    }
                }
            }
        if (!waits && (checked || pass >= PRUNED_CARD_PASSES)) return checked
    }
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
            marmotIo { timelineRowById(request.accountRef, request.groupIdHex, messageIdHex) }
        }
    if (read.isFailure) return null
    val row = read.getOrNull()
    return when {
        row == null || row.deleted -> 0uL
        else -> row.retentionExpiresAt?.takeIf { it > 0uL } ?: ULong.MAX_VALUE
    }
}
