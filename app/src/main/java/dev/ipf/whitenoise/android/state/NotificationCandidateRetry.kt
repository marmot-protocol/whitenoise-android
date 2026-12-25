package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.notifications.PushWakeDiagnostics
import dev.ipf.whitenoise.android.notifications.PushWakeEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The most updates that may wait for a retry at once; a further unreadable one is withheld as before. */
private const val MAX_PENDING_CANDIDATE_RETRIES = 64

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

/**
 * Posts one eligible update. Returns whether a card was written that late content may still enrich. A candidate
 * whose state cannot be read is not posted here, but read again by [retryUnreadableCandidate].
 */
internal suspend fun WhiteNoiseAppState.postInitialNotificationUpdate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
): Boolean {
    appStateDebug {
        "notification eligibility outcome=${if (firstPost.shouldPost) "post" else "skip"} " +
            "trigger=${update.trigger} app_lock=${appLock.screenVisible} engine_muted=${firstPost.engineMuted}"
    }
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
    val unreadable = firstPost.shouldPost && candidateState == NotificationCandidateState.Unknown
    if (unreadable && notificationCandidateGate.retries.tryAcquire()) {
        retryUnreadableCandidate(update, firstPost, receivedAtElapsedMs)
        return false
    }
    return postDecidedCandidate(update, firstPost, receivedAtElapsedMs, candidateState)
}

/** Writes the card [candidateState] allows. Returns whether late content may still enrich it. */
private suspend fun WhiteNoiseAppState.postDecidedCandidate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
    candidateState: NotificationCandidateState,
): Boolean {
    when (candidateState) {
        NotificationCandidateState.Unread -> return writeInitialNotification(update, firstPost, receivedAtElapsedMs)
        is NotificationCandidateState.AgentFailure ->
            postAgentFailure(update, firstPost, receivedAtElapsedMs, candidateState)
        else -> PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
    }
    return false
}

/**
 * Reads an unreadable candidate again after each of [notificationCandidateRetryDelaysMillis], off the serial
 * listener. MDK reports each notification once, so without this a read that failed while the database was busy
 * would lose the alert. It still fails closed: nothing is posted until a read succeeds, and a candidate that stays
 * unreadable is withheld. The caller has taken a place in the gate's retries, which this gives back.
 */
private fun WhiteNoiseAppState.retryUnreadableCandidate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
) {
    val retries = notificationCandidateGate.retries
    notificationScope.launch {
        try {
            val settled =
                notificationCandidateRetryDelaysMillis.any { waitMillis ->
                    delay(waitMillis)
                    retries.inTurn { settleCandidate(update, firstPost, receivedAtElapsedMs) }
                }
            if (!settled) PushWakeDiagnostics.event(PushWakeEvent.Suppressed)
        } finally {
            retries.release()
            signalNotificationDrain()
        }
    }
}

/**
 * One further read of a candidate. Returns false only when its state is still unreadable. The first post's fences
 * are checked before and at the write, so opening the app, changing the account or removing the message ends it.
 */
private suspend fun WhiteNoiseAppState.settleCandidate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    receivedAtElapsedMs: Long,
): Boolean {
    try {
        val candidateState =
            if (isCandidateRetryAllowed(update, firstPost)) {
                notificationCandidateGate.measuredPostState(update)
            } else {
                NotificationCandidateState.Removed
            }
        if (candidateState == NotificationCandidateState.Unknown) return false
        postBeforeNotificationEnrichment(
            post = { postDecidedCandidate(update, firstPost, receivedAtElapsedMs, candidateState) },
            scheduleEnrichment = { scheduleNotificationEnrichment(update, firstPost, receivedAtElapsedMs) },
        )
        return true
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
