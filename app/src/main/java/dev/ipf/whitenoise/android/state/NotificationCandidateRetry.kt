package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.PushWakeDiagnostics
import dev.ipf.whitenoise.android.notifications.PushWakeEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The most updates that may wait for a retry at once; a further unreadable one is withheld as before. */
private const val MAX_PENDING_CANDIDATE_RETRIES = 64

/** Consecutive ambiguous row lookups before a swept waiting candidate settles as removed, matching card sweeps. */
private const val AMBIGUOUS_ROW_SETTLE_ATTEMPTS = 3

/**
 * The waits before each further read of an unreadable candidate. The first one fits inside a push wake, and
 * together they outlast a database lock held for MDK's whole busy timeout. Tests shorten them.
 */
@Volatile
@set:VisibleForTesting
internal var notificationCandidateRetryDelaysMillis: List<Long> = listOf(1_000L, 5_000L, 15_000L, 30_000L)

/** Bounds the unreadable candidates waiting in memory and reads them one at a time. Confined to the main thread. */
internal class NotificationCandidateRetries {
    private val turn = Mutex()
    private var pending = 0

    /** Whether an unreadable candidate still waits, so a push wake must not end yet. */
    val hasPending: Boolean get() = pending > 0

    /** Takes a place that [release] gives back, or returns false when all are taken. */
    fun tryAcquire(): Boolean {
        val free = pending < MAX_PENDING_CANDIDATE_RETRIES
        if (free) pending += 1
        return free
    }

    /** Gives back a place taken with [tryAcquire]. */
    fun release() {
        pending -= 1
    }

    /** Runs [attempt] after the attempts already waiting, so a chat's messages keep their order. */
    suspend fun inTurn(attempt: suspend () -> Boolean): Boolean = turn.withLock { attempt() }
}

/** One first post waiting for another read. [isWanted] turns false once its chat was opened or its account left. */
private class WaitingCandidate(
    val update: NotificationUpdateFfi,
    val firstPost: NotificationFirstPost,
    val receivedAtElapsedMs: Long,
    val isWanted: () -> Boolean,
) {
    var ambiguousRowLookups: Int = 0
}

/** What came of the card a decided candidate asked for. */
private enum class CandidatePost {
    /** Written, and late content may still enrich it. */
    Enrichable,

    /** Written in its final form, or not wanted. */
    Settled,

    /** The write was turned down. */
    Refused,
}

/**
 * Posts one eligible update. Returns whether a card was written that late content may still enrich. A candidate
 * whose state cannot be read, or whose write was turned down by the app being opened or left or by a sweep of
 * expired messages, is not lost here: it is taken up again by [retryCandidate].
 */
internal suspend fun WhiteNoiseAppState.postInitialNotificationUpdate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
): Boolean {
    appStateDebug {
        "notification eligibility outcome=${if (firstPost.shouldPost) "post" else "skip"} " +
            "trigger=${update.trigger} app_lock=${appLock.coversApp} engine_muted=${firstPost.engineMuted}"
    }
    val sweeps = ConversationCardPostSynchronizer.sweepGeneration
    val gateStartedAt = SystemClock.elapsedRealtime()
    val candidateState =
        if (firstPost.shouldPost) {
            notificationCandidateGate.measuredPostState(update)
        } else {
            NotificationCandidateState.Unknown
        }
    recordNotificationFirstPostTiming(
        stage = NotificationFirstPostTimingStage.CandidateGateComplete,
        receivedAtElapsedMs = receivedAtElapsedMs,
        stageStartedAtElapsedMs = gateStartedAt,
        outcome = candidateState.logValue,
    )
    val readScope = currentNotificationUpdateReadScope(update.accountRef, update.groupIdHex)
    val mayRetry = {
        firstPost.shouldPost &&
            readScope?.isUnopened?.invoke() != false &&
            notificationCandidateGate.retries.tryAcquire()
    }
    if (isReadAgain(candidateState) && mayRetry()) {
        retryCandidate(update, firstPost, receivedAtElapsedMs)
        return false
    }
    val outcome = postDecidedCandidate(update, firstPost, receivedAtElapsedMs, candidateState)
    if (outcome == CandidatePost.Refused && isRefusalPassing(firstPost.epoch, sweeps) && mayRetry()) {
        retryCandidate(update, firstPost, receivedAtElapsedMs)
    }
    return outcome == CandidatePost.Enrichable
}

/**
 * Whether [state], read on arrival, is worth another read. A hide list that cannot be opened gets only the first
 * retry, which fits inside a push wake, and none when it is already known not to open by itself. After that the
 * message posts without its content (see [settleCandidate]).
 */
private fun WhiteNoiseAppState.isReadAgain(state: NotificationCandidateState): Boolean =
    when (state) {
        NotificationCandidateState.Unknown -> true
        NotificationCandidateState.UnreadHiddenListUnavailable -> !hiddenMessageStoreRecovery().needsAttention.value
        else -> false
    }

/**
 * Whether a write under [epoch] was turned down by the app being opened or left, or by a sweep of expired
 * messages since [sweeps], not by the message. A sweep of another chat counts too and costs at most one more read.
 */
private fun WhiteNoiseAppState.isRefusalPassing(
    epoch: Long,
    sweeps: Long,
): Boolean =
    !notificationPostEpoch.isCurrent(epoch) ||
        ConversationCardPostSynchronizer.sweepGeneration != sweeps

/** Writes the card [candidateState] allows. */
private suspend fun WhiteNoiseAppState.postDecidedCandidate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
    candidateState: NotificationCandidateState,
): CandidatePost {
    var whenDone = CandidatePost.Settled
    val done =
        when (candidateState) {
            NotificationCandidateState.Unread -> {
                whenDone = CandidatePost.Enrichable
                writeInitialNotification(update, firstPost, receivedAtElapsedMs)
            }
            is NotificationCandidateState.AgentFailure ->
                postAgentFailure(update, firstPost, receivedAtElapsedMs, candidateState)
            NotificationCandidateState.UnreadHiddenListUnavailable ->
                postWithoutContent(update, firstPost, receivedAtElapsedMs)
            else -> {
                PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
                true
            }
        }
    return if (done) whenDone else CandidatePost.Refused
}

/**
 * Posts the card App Lock uses, without names or text, for an unread message that may be one this device hid. The
 * person still learns that something arrived, and nothing hidden is shown (#5909). Returns whether it was written.
 */
private suspend fun WhiteNoiseAppState.postWithoutContent(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
): Boolean {
    val posted =
        showRedactedNotificationUpdate(update, firstPost) { noteNotificationWritten(update, receivedAtElapsedMs) }
    PushWakeDiagnostics.event(if (posted) PushWakeEvent.Posted else PushWakeEvent.Suppressed)
    return posted
}

/** Records that [update]'s card is on screen: its profile repeat is used up and its first-post time is known. */
internal fun WhiteNoiseAppState.noteNotificationWritten(
    update: NotificationUpdateFfi,
    receivedAtElapsedMs: Long,
) {
    notificationProfileRepeats.finish(update, posted = true, nowMs = System.currentTimeMillis())
    recordNotificationFirstPostTiming(
        stage = NotificationFirstPostTimingStage.NotifyWritten,
        receivedAtElapsedMs = receivedAtElapsedMs,
        outcome = "posted",
    )
}

/**
 * Takes a candidate up again after each of [notificationCandidateRetryDelaysMillis], off the serial listener. MDK
 * reports each notification once, so without this a read that failed while the database was busy would lose the
 * alert. It still fails closed: nothing is posted until a read succeeds, and a candidate that stays unreadable is
 * withheld. An unread message whose hide list alone stays shut does not use the later waits: a push wake may be over
 * by then. Opening the message's own chat ends it, even if the chat is left again before the next read. The caller has
 * taken a place in the gate's retries, which this gives back.
 */
private fun WhiteNoiseAppState.retryCandidate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
) {
    val retries = notificationCandidateGate.retries
    val accountKnown = isAccountPresent(update.accountRef)
    // Undispatched, so no opening of the chat fits between the caller's last check and this watch.
    notificationScope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            val settled =
                watchingConversationOpen(update.accountRef, update.groupIdHex) { isUnopened ->
                    val candidate =
                        WaitingCandidate(update, firstPost, receivedAtElapsedMs) {
                            isUnopened() && (!accountKnown || isAccountPresent(update.accountRef))
                        }
                    val waits = notificationCandidateRetryDelaysMillis
                    waits.indices.any { index ->
                        delay(waits[index])
                        retries.inTurn { settleCandidate(candidate, last = index == waits.lastIndex) }
                    }
                }
            if (!settled) PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
        } finally {
            retries.release()
            signalNotificationDrain()
        }
    }
}

/** Whether [accountRef] is one of this device's accounts. */
private fun WhiteNoiseAppState.isAccountPresent(accountRef: String): Boolean = accounts.any { it.label == accountRef }

/**
 * One further read of a candidate. Returns false when it must be taken up again: its state is still unreadable, or
 * the app was opened or left or expired messages were swept during this attempt. Each attempt therefore captures its
 * own post generation, while the account and removal fences stay those of the message's arrival. An unread message
 * whose hide list is still shut posts without its content here, as does any message while App Lock covers the app.
 */
@Suppress("ReturnCount") // Each fence ends the attempt before the next read starts.
private suspend fun WhiteNoiseAppState.settleCandidate(
    candidate: WaitingCandidate,
    last: Boolean,
): Boolean {
    val update = candidate.update
    try {
        if (!candidate.isWanted()) {
            PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
            return true
        }
        val epoch = notificationPostEpoch.capture()
        val sweeps = ConversationCardPostSynchronizer.sweepGeneration
        // The chat may have been muted since the message arrived. The last read falls back to what arrival knew.
        val engineMuted =
            engineNotificationMutedOrNull(update) ?: if (last) candidate.firstPost.engineMuted else return false
        val attempt = candidate.firstPost.copy(epoch = epoch, engineMuted = engineMuted)
        if (!candidate.isWanted() || !isCandidateRetryAllowed(update, attempt)) {
            val passing = candidate.isWanted() && isRefusalPassing(epoch, sweeps)
            if (!passing) PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
            return !passing
        }
        var rowLookupAmbiguous = false
        val candidateState =
            notificationStateAfterWait(update, attempt) {
                rowLookupAmbiguous = true
                ++candidate.ambiguousRowLookups >= AMBIGUOUS_ROW_SETTLE_ATTEMPTS
            }
        if (!rowLookupAmbiguous) candidate.ambiguousRowLookups = 0
        if (candidateState == NotificationCandidateState.Unknown) return false
        if (!candidate.isWanted()) {
            PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
            return true
        }
        val outcome = postDecidedCandidate(update, attempt, candidate.receivedAtElapsedMs, candidateState)
        if (outcome == CandidatePost.Enrichable) {
            scheduleNotificationEnrichment(update, attempt, candidate.receivedAtElapsedMs)
        }
        return outcome != CandidatePost.Refused || !isRefusalPassing(epoch, sweeps)
    } finally {
        notificationProfileRepeats.finish(update, posted = false, nowMs = System.currentTimeMillis())
    }
}

/** Whether the captured first post may still be written. The write itself decides about a reaction's quote. */
private fun WhiteNoiseAppState.isCandidateRetryAllowed(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
): Boolean =
    isNotificationGenerationPostAllowed(
        update = update.copy(reactedToPreview = null),
        postEpoch = firstPost.epoch,
        accountCacheEpoch = firstPost.accountCacheEpoch,
        engineMuted = firstPost.engineMuted,
        requireUnlocked = false,
        directConversation = update.isDm || firstPost.profileDirectConversation,
        reserveRepeat = true,
    )

/**
 * The conversation's mute setting in MDK, or null when it cannot be read. It prefers the active account's backing
 * chat row, which stays current while the published list pauses in the background, and otherwise reads MDK's
 * settings, which also covers a cold push wake without UI-owned controllers.
 */
internal suspend fun WhiteNoiseAppState.engineNotificationMutedOrNull(update: NotificationUpdateFfi): Boolean? {
    // Hex ids compare case-insensitively (projector idiom): a casing drift here would silently miss a mute.
    if (activeAccountRef == update.accountRef) {
        chatsController?.chatItemForGroup(update.groupIdHex)?.let { return it.engineMuted() }
    }
    return runCatchingCancellable {
        chatMuteRepository.settings(update.accountRef, update.groupIdHex).getOrThrow().muted
    }.getOrNull()
}
