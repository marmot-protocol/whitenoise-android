package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Drives one account's People you follow check from MDK's rows. [load] rereads the cached rows, network-free, for the
 * New message entry. [start] begins a visit: it reads every row, then runs bounded MDK refresh rounds while follows
 * still need a check, polling the rows so partial results appear. [stop] ends the visit, ignores any later result and
 * cancels the visit's MDK refresh through [cleanup], because cancelling the await does not stop MDK's task.
 */
internal class FriendsOnMarmotDiscovery(
    private val reader: FollowAvailabilityReader,
    private val scope: CoroutineScope,
    private val cleanup: FollowAvailabilityCleanup,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    private val timing: FriendsOnMarmotTiming = FriendsOnMarmotTiming(),
) {
    private val mutableState = MutableStateFlow(FriendsOnMarmotState())
    val state: StateFlow<FriendsOnMarmotState> = mutableState.asStateFlow()
    private var job: Job? = null
    private var run = 0L
    private var visitStart: Long? = null

    /** The live visit's MDK refresh call, with the operation MDK reported before it began. */
    private var inFlight: InFlightRefresh? = null

    /** Rereads the cached rows unless a visit is running; the last visit's counts and phase are kept. */
    @Suppress("TooGenericExceptionCaught") // An unreadable cache only leaves the entry's generic subtitle.
    fun load() {
        if (job?.isActive == true) return
        val current = ++run
        val since = visitStart ?: nowSeconds()
        job =
            scope.launch {
                try {
                    readAndPublish(current, since, phase = null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
    }

    /** Begins a fresh visit; Try again calls this too, so earlier failures are checked again. */
    fun start() {
        job?.cancel()
        val current = ++run
        val sessionStart = nowSeconds()
        visitStart = sessionStart
        update(current) {
            val phase = if (it.loaded) FriendsOnMarmotPhase.Checking else FriendsOnMarmotPhase.Loading
            it.copy(phase = phase, failed = 0, unchecked = 0, error = null)
        }
        job = scope.launch { runVisit(current, sessionStart) }
    }

    /** Ends the visit. The ready rows stay for the entry count; later results are discarded. */
    fun stop() {
        run++
        job?.cancel()
        job = null
        inFlight?.let { refresh ->
            inFlight = null
            cleanup.enqueue { cancelNativeRefresh(refresh.baseline) }
        }
        mutableState.update { state ->
            if (state.phase == FriendsOnMarmotPhase.Done || state.phase == FriendsOnMarmotPhase.Failed) {
                state
            } else {
                state.copy(phase = FriendsOnMarmotPhase.Idle)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Host and runtime failures keep the cached ready rows with a retry.
    private suspend fun runVisit(
        current: Long,
        sessionStart: Long,
    ) {
        try {
            val first = readAndPublish(current, sessionStart, FriendsOnMarmotPhase.Checking)
            val last = refreshRounds(current, sessionStart, first)
            update(current) {
                it.copy(phase = FriendsOnMarmotPhase.Done, failed = last.failed, unchecked = last.needsCheck)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val error =
                privacySafeErrorPresentation(
                    "FOLLOW_AVAILABILITY",
                    failure,
                    AppText.Resource(R.string.friends_on_marmot_error),
                )
            update(current) { it.copy(phase = FriendsOnMarmotPhase.Failed, error = error) }
        }
    }

    /**
     * Continues while follows need a check, up to one round per hundred follows plus one. The first round also runs
     * when only this visit's failures remain, so Try again within the same second still asks MDK. A throttled refresh
     * is retried every few seconds within its per-round budget, and a cancelled one is retried a bounded number of
     * times; neither is a round.
     */
    private suspend fun refreshRounds(
        current: Long,
        sessionStart: Long,
        first: FollowAvailabilitySummary,
    ): FollowAvailabilitySummary {
        var summary = first
        var rounds = 0
        var cancelled = 0
        var throttledMillis = 0L
        var gaveUp = false
        while (!gaveUp && followAvailabilityWantsRound(summary, rounds)) {
            val status = refreshOnce(current, sessionStart)
            when (status.phase) {
                FollowAvailabilityRefreshPhaseFfi.THROTTLED -> {
                    gaveUp = throttledMillis >= timing.throttleBudgetMillis
                    if (!gaveUp) {
                        delay(timing.throttleRetryMillis)
                        throttledMillis += timing.throttleRetryMillis
                    }
                }
                FollowAvailabilityRefreshPhaseFfi.FAILED -> {
                    publishQuietly(current, sessionStart)
                    throw FollowAvailabilityRefreshFailed()
                }
                FollowAvailabilityRefreshPhaseFfi.CANCELLED -> {
                    summary = readAndPublish(current, sessionStart, FriendsOnMarmotPhase.Checking)
                    gaveUp = ++cancelled > MAX_CANCELLED_RETRIES
                }
                else -> {
                    rounds++
                    throttledMillis = 0L
                    summary = readAndPublish(current, sessionStart, FriendsOnMarmotPhase.Checking)
                    if (followAvailabilityWantsRound(summary, rounds)) {
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Waiting) }
                        delay(timing.roundGapMillis)
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Checking) }
                    }
                }
            }
        }
        return summary
    }

    /** Awaits one MDK refresh while polling its committed rows; an earlier screen's cancel lands first. */
    private suspend fun refreshOnce(
        current: Long,
        sessionStart: Long,
    ): FollowAvailabilityRefreshStatusFfi {
        cleanup.awaitPending()
        val refresh = InFlightRefresh(baseline = reader.status().operationId)
        if (current != run) throw CancellationException("visit ended")
        inFlight = refresh
        try {
            return coroutineScope {
                val poll = launch { pollRows(current, sessionStart) }
                try {
                    reader.refresh()
                } finally {
                    poll.cancel()
                }
            }
        } finally {
            if (inFlight === refresh) inFlight = null
        }
    }

    private suspend fun pollRows(
        current: Long,
        sessionStart: Long,
    ) {
        while (true) {
            delay(timing.pollMillis)
            publishQuietly(current, sessionStart)
        }
    }

    /** A best-effort read; a missed one is replaced by the next poll or the round's final read. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun publishQuietly(
        current: Long,
        sessionStart: Long,
    ) {
        try {
            readAndPublish(current, sessionStart, FriendsOnMarmotPhase.Checking)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /** Reads every row and publishes the counts; a null [phase] keeps the current one. */
    private suspend fun readAndPublish(
        current: Long,
        sessionStart: Long,
        phase: FriendsOnMarmotPhase?,
    ): FollowAvailabilitySummary {
        val summary = summarizeFollowAvailability(reader.pageAll(), sessionStart)
        update(current) {
            it.copy(
                phase = phase ?: it.phase,
                loaded = true,
                total = summary.total,
                checked = summary.total - summary.needsCheck,
                failed = summary.failed,
                unchecked = summary.needsCheck,
                readyIds = summary.readyIds,
            )
        }
        return summary
    }

    /** Applies [transform] only while [current] is still the live run, so stale and post-stop results are dropped. */
    private fun update(
        current: Long,
        transform: (FriendsOnMarmotState) -> FriendsOnMarmotState,
    ) {
        if (current == run) mutableState.update(transform)
    }

    /**
     * Cancels the left visit's refresh. MDK may not have admitted it yet, so this polls briefly until the refresh is
     * running (cancel it) or an operation other than [baseline] has ended (nothing left to cancel).
     */
    @Suppress("TooGenericExceptionCaught") // Best-effort: a finished or replaced refresh has nothing to cancel.
    private suspend fun cancelNativeRefresh(baseline: ULong?) {
        try {
            repeat(CANCEL_ATTEMPTS) { attempt ->
                val status = reader.status()
                val operationId = status.operationId
                if (status.phase == FollowAvailabilityRefreshPhaseFfi.RUNNING && operationId != null) {
                    reader.cancel(operationId)
                    return
                }
                if (operationId != null && operationId != baseline) return
                if (attempt < CANCEL_ATTEMPTS - 1) delay(CANCEL_POLL_MILLIS)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private class InFlightRefresh(
        val baseline: ULong?,
    )
}

/** MDK ended a refresh as FAILED; the visit shows the retryable check error. */
internal class FollowAvailabilityRefreshFailed : IllegalStateException("follow availability refresh failed")

private const val MILLIS_PER_SECOND = 1_000L
private const val MAX_CANCELLED_RETRIES = 2
private const val CANCEL_ATTEMPTS = 12
private const val CANCEL_POLL_MILLIS = 250L
