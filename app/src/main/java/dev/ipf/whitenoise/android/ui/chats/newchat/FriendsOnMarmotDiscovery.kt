package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Drives one account's People you follow check from MDK's rows. [load] rereads the cached rows, network-free, for the
 * New message entry. [start] begins a visit: it reads every row, then runs bounded MDK refresh rounds while follows
 * still need a check, polling the rows so partial results appear. [stop] ends the visit, ignores any later result and
 * cancels the visit's MDK refresh through [cleanup], because cancelling the await does not stop MDK's task. Each read
 * of the live run also publishes its ready follows to [readyPeople], the same account's app-wide snapshot.
 */
internal class FriendsOnMarmotDiscovery(
    private val reader: FollowAvailabilityReader,
    private val scope: CoroutineScope,
    private val cleanup: FollowAvailabilityCleanup,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    private val timing: FriendsOnMarmotTiming = FriendsOnMarmotTiming(),
    internal val readyPeople: ReadyPeopleSource? = null,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val mutableState = MutableStateFlow(FriendsOnMarmotState())
    val state: StateFlow<FriendsOnMarmotState> = mutableState.asStateFlow()
    private var visitJob: Job? = null
    private var readJob: Job? = null
    private var run = 0L

    /** A follow change arrived while a visit was running; the visit rereads the rows when it ends. */
    private var reloadPending = false
    private var visitStart: Long? = null

    /** The live visit's MDK refresh call, with the operation MDK reported before it began. */
    private var inFlight: InFlightRefresh? = null

    /**
     * Rereads the cached rows; the last visit's counts and phase are kept. A newer call replaces an unfinished reread,
     * and a call during a visit is deferred until the visit ends, so a follow change is never lost.
     */
    @Suppress("TooGenericExceptionCaught") // An unreadable cache only leaves the entry's generic subtitle.
    fun load() {
        if (visitJob?.isActive == true) {
            reloadPending = true
            return
        }
        readJob?.cancel()
        val current = ++run
        val since = visitStart ?: nowSeconds()
        readJob =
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
        readJob?.cancel()
        visitJob?.cancel()
        reloadPending = false
        val current = ++run
        val sessionStart = nowSeconds()
        visitStart = sessionStart
        update(current) {
            val phase = if (it.loaded) FriendsOnMarmotPhase.Checking else FriendsOnMarmotPhase.Loading
            it.copy(phase = phase, failed = 0, unchecked = 0, error = null)
        }
        visitJob = scope.launch { runVisit(current, sessionStart) }
    }

    /** Ends the visit. The ready rows stay for the entry count; later results are discarded. */
    fun stop() {
        val reread = reloadPending || readJob?.isActive == true
        run++
        // Taken before the cancel: on an immediate dispatcher the refresh's finally clears it during cancel().
        val refresh = inFlight
        inFlight = null
        visitJob?.cancel()
        visitJob = null
        readJob?.cancel()
        readJob = null
        reloadPending = false
        refresh?.let { cleanup.enqueue { cancelNativeRefresh(it.baseline) } }
        mutableState.update { state ->
            if (state.phase == FriendsOnMarmotPhase.Done || state.phase == FriendsOnMarmotPhase.Failed) {
                state
            } else {
                state.copy(phase = FriendsOnMarmotPhase.Idle)
            }
        }
        if (reread) load()
    }

    /** Reads the rows, runs the refresh rounds and ends as Done, or as Failed with a retryable error. */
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
        if (reloadPending && current == run) {
            reloadPending = false
            visitJob = null // The visit is over; hand the reread to load() so stop() restarts it if interrupted.
            load()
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
                    publishQuietly(current, sessionStart, FriendsOnMarmotPhase.Checking)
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

    /**
     * Awaits one MDK refresh while polling its progress; an earlier screen's cancel lands first. A thrown failure still
     * publishes the rows MDK committed before it.
     */
    @Suppress("TooGenericExceptionCaught") // Rethrown after the reread.
    private suspend fun refreshOnce(
        current: Long,
        sessionStart: Long,
    ): FollowAvailabilityRefreshStatusFfi {
        cleanup.awaitPending()
        val refresh = InFlightRefresh(baseline = reader.status().operationId)
        currentCoroutineContext().ensureActive() // A visit that ended during the status read never begins a refresh.
        inFlight = refresh
        try {
            return coroutineScope {
                val poll = launch { pollRound(current, sessionStart, refresh.baseline) }
                try {
                    reader.refresh()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    publishQuietly(current, sessionStart, FriendsOnMarmotPhase.Checking)
                    throw failure
                } finally {
                    poll.cancel()
                }
            }
        } finally {
            if (inFlight === refresh) inFlight = null
        }
    }

    /**
     * Follows a running round through MDK's refresh status, whose counts cover only this round and may include follows
     * already counted as checked, so the page-wide counts always come from the rows. The rows are reread at once when
     * MDK reports a new ready follow, and otherwise at most every [FriendsOnMarmotTiming.rowRereadMillis] while the
     * round moves, so a long follow list is not paged on every poll. A status for [baseline], the operation before this
     * refresh, is not this round's, and a failed reread is retried on the next poll.
     */
    private suspend fun pollRound(
        current: Long,
        sessionStart: Long,
        baseline: ULong?,
    ) {
        var readyRead = 0u
        var completedRead = 0u
        var sinceRead = 0L
        while (true) {
            delay(timing.pollMillis)
            sinceRead += timing.pollMillis
            val status = reader.statusOrNull()
            if (status != null && status.operationId != null && status.operationId != baseline) {
                val newReady = status.ready > readyRead
                val moved = status.completed > completedRead && sinceRead >= timing.rowRereadMillis
                if ((newReady || moved) && publishQuietly(current, sessionStart, phase = null)) {
                    readyRead = status.ready
                    completedRead = status.completed
                    sinceRead = 0L
                }
            }
        }
    }

    /** A best-effort read, true when it published; a missed one is replaced by a later poll or the round's end. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun publishQuietly(
        current: Long,
        sessionStart: Long,
        phase: FriendsOnMarmotPhase?,
    ): Boolean =
        try {
            readAndPublish(current, sessionStart, phase)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }

    /** Reads every row and summarizes availability off-main, publishing counts on the caller's dispatcher. */
    private suspend fun readAndPublish(
        current: Long,
        sessionStart: Long,
        phase: FriendsOnMarmotPhase?,
    ): FollowAvailabilitySummary {
        val ticket = readyPeople?.startRead()
        val summary =
            withContext(computeDispatcher) {
                summarizeFollowAvailability(reader.pageAll(), sessionStart)
            }
        if (ticket != null && current == run) readyPeople?.publish(ticket, summary.readyIds)
        update(current) {
            it.copy(
                phase = phase ?: it.phase,
                loaded = true,
                total = summary.total,
                checked = summary.total - summary.needsCheck,
                failed = summary.failed,
                unchecked = summary.needsCheck,
                readyIds = summary.readyIds,
                loadedRevision = ticket?.revision,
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

/** A best-effort status read; a missed one is replaced by the next poll. */
@Suppress("TooGenericExceptionCaught")
private suspend fun FollowAvailabilityReader.statusOrNull(): FollowAvailabilityRefreshStatusFfi? =
    try {
        status()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

/** MDK ended a refresh as FAILED; the visit shows the retryable check error. */
internal class FollowAvailabilityRefreshFailed : IllegalStateException("follow availability refresh failed")

private const val MILLIS_PER_SECOND = 1_000L
private const val MAX_CANCELLED_RETRIES = 2
private const val CANCEL_ATTEMPTS = 12
private const val CANCEL_POLL_MILLIS = 250L
