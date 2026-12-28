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
 * New message entry. [start] reads every row, then runs bounded MDK refresh rounds while follows still need a check,
 * polling the rows so partial results appear. [retire] ignores later results and cancels the current native refresh
 * through [cleanup] because cancelling the await does not stop MDK's task. Each read of the live run also publishes
 * its ready follows to [readyPeople], the same account's app-wide snapshot.
 */
@Suppress("TooManyFunctions") // One visit owns the native refresh, its cancellation and its projection.
internal class FriendsOnMarmotDiscovery(
    private val reader: FollowAvailabilityReader,
    private val scope: CoroutineScope,
    private val cleanup: FollowAvailabilityCleanup,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    private val timing: FriendsOnMarmotTiming = FriendsOnMarmotTiming(),
    internal val readyPeople: ReadyPeopleSource? = null,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val requestWork: ((FriendsOnMarmotDiscovery, Boolean) -> Unit)? = null,
    private val currentAccount: () -> Boolean = { true },
) {
    private val mutableState = MutableStateFlow(FriendsOnMarmotState())
    val state: StateFlow<FriendsOnMarmotState> = mutableState.asStateFlow()
    private var visitJob: Job? = null
    private var readJob: Job? = null
    private var run = 0L
    private var retired = false

    /** A follow change arrived while a visit was running; the visit rereads the rows when it ends. */
    private var reloadPending = false
    private var visitStart: Long? = null

    /** A cold completed receipt describes the Worker, but its rows still need to reach the screen. */
    private var restoringCompletedCheck = false

    /** The live visit's MDK refresh call, with the operation MDK reported before it began. */
    private var inFlight: InFlightRefresh? = null

    /**
     * Rereads the cached rows; the last visit's counts and phase are kept. A newer call replaces an unfinished reread,
     * and a call during a visit is deferred until the visit ends, so a follow change is never lost.
     */
    @Suppress("TooGenericExceptionCaught") // A completed check that cannot be read must expose retry.
    fun load() {
        if (retired) return
        if (visitJob?.isActive == true) {
            reloadPending = true
            return
        }
        readJob?.cancel()
        val current = ++run
        val since = visitStart ?: nowSeconds()
        val restoredPhase = FriendsOnMarmotPhase.Done.takeIf { restoringCompletedCheck }
        readJob =
            scope.launch {
                try {
                    readAndPublish(current, since, restoredPhase)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (restoredPhase != null) {
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Failed, error = savedCheckError()) }
                    }
                }
                if (current == run && currentAccount()) restoringCompletedCheck = false
            }
    }

    /** Opens the page for the first time, or rejoins the current or completed check. */
    fun enter() {
        if (retired) return
        if (requestWork != null) {
            requestWork.invoke(this, false)
        } else if (state.value.phase == FriendsOnMarmotPhase.Idle) {
            start()
        }
    }

    /** Starts the first check or an explicit retry. Each account can have only one check in progress. */
    fun start() {
        if (retired || visitJob?.isActive == true) return
        if (requestWork != null) {
            requestWork.invoke(this, true)
            return
        }
        val sessionStart = nowSeconds()
        val current = beginVisit(sessionStart)
        visitJob = scope.launch { runVisit(current, sessionStart, resuming = false) }
    }

    /** Fences the prior cache read while keeping its ready rows visible until the new read completes. */
    private fun beginVisit(sessionStart: Long): Long {
        readJob?.cancel()
        reloadPending = false
        restoringCompletedCheck = false
        val current = ++run
        visitStart = sessionStart
        update(current) {
            val phase = if (it.loaded) FriendsOnMarmotPhase.Checking else FriendsOnMarmotPhase.Loading
            it.copy(phase = phase, failed = 0, unchecked = 0, error = null)
        }
        return current
    }

    /** A worker executes the visit in its own cancellable scope so Android can pause the exact native refresh. */
    suspend fun runScheduled(
        sessionStart: Long,
        resuming: Boolean,
    ): FriendsOnMarmotVisitOutcome =
        try {
            coroutineScope {
                if (retired || !currentAccount()) {
                    return@coroutineScope FriendsOnMarmotVisitOutcome(FriendsOnMarmotPhase.Idle)
                }
                val current = beginVisit(sessionStart)
                visitJob = currentCoroutineContext()[Job]
                try {
                    val unanswered = runVisit(current, sessionStart, resuming)
                    FriendsOnMarmotVisitOutcome(state.value.phase, unanswered)
                } finally {
                    if (current == run) {
                        visitJob = null
                        if (state.value.phase == FriendsOnMarmotPhase.Checking) {
                            update(current) { it.copy(phase = FriendsOnMarmotPhase.Waiting) }
                        }
                        if (reloadPending) {
                            reloadPending = false
                            load()
                        }
                    }
                }
            }
        } catch (_: SetupDeferred) {
            // WorkManager may also have stopped the outer Worker while the visit was unwinding.
            currentCoroutineContext().ensureActive()
            FriendsOnMarmotVisitOutcome(FriendsOnMarmotPhase.Waiting)
        }

    /** Rebuilds the visible result from the receipt and native cache unless a live visit owns the projection. */
    fun restore(request: FriendsOnMarmotRequest) {
        if (retired || visitJob?.isActive == true || !currentAccount()) return
        val sameCompletedCheck = visitStart == request.startedAt && state.value.phase == FriendsOnMarmotPhase.Done
        restoringCompletedCheck = request.phase == FriendsOnMarmotRequestPhase.Done && !sameCompletedCheck
        visitStart = request.startedAt
        mutableState.update { state ->
            when (request.phase) {
                FriendsOnMarmotRequestPhase.Done -> {
                    val phase = if (restoringCompletedCheck) FriendsOnMarmotPhase.Loading else FriendsOnMarmotPhase.Done
                    state.copy(phase = phase, error = null)
                }
                FriendsOnMarmotRequestPhase.Failed -> {
                    state.copy(phase = FriendsOnMarmotPhase.Failed, error = savedCheckError())
                }
                else -> state.copy(phase = FriendsOnMarmotPhase.Waiting, error = null)
            }
        }
        load()
    }

    /** Offers retry after admission fails without inventing a receipt or overriding a live worker. */
    fun showRequestFailure() {
        if (retired || visitJob?.isActive == true || !currentAccount()) return
        readJob?.cancel()
        restoringCompletedCheck = false
        update(++run) { it.copy(phase = FriendsOnMarmotPhase.Failed, error = savedCheckError()) }
    }

    /** Lets account teardown wait for the attempt to cancel the native operation it retired. */
    suspend fun awaitCleanup() = cleanup.awaitPending()

    /** Ends the visit. The ready rows stay for the entry count; later results are discarded. */
    fun stop() = stop(null)

    /** Ends only the live visit so its Worker can retry after setup becomes ready. */
    fun deferForSetup() {
        if (visitJob != null) stop(SetupDeferred())
    }

    private fun stop(cause: CancellationException?) {
        val reread = reloadPending || readJob?.isActive == true
        run++
        // Taken before the cancel: on an immediate dispatcher the refresh's finally clears it during cancel().
        val refresh = inFlight
        inFlight = null
        visitJob?.cancel(cause)
        visitJob = null
        readJob?.cancel()
        readJob = null
        reloadPending = false
        refresh?.let(::scheduleRefreshCancellation)
        mutableState.update { state ->
            if (state.phase == FriendsOnMarmotPhase.Done || state.phase == FriendsOnMarmotPhase.Failed) {
                state
            } else {
                state.copy(phase = FriendsOnMarmotPhase.Idle)
            }
        }
        if (reread) load()
    }

    /** Stops on account teardown or runtime replacement and prevents a stale page from restarting the check. */
    fun retire() {
        retired = true
        stop()
    }

    /** Reads the rows, runs the refresh rounds and ends as Done, or as Failed with a retryable error. */
    @Suppress("TooGenericExceptionCaught") // Host and runtime failures keep the cached ready rows with a retry.
    private suspend fun runVisit(
        current: Long,
        sessionStart: Long,
        resuming: Boolean,
    ): String? {
        val unanswered =
            try {
                val first = readRound(current, sessionStart)
                val last = refreshRounds(current, sessionStart, first, resuming)
                update(current) {
                    it.copy(phase = FriendsOnMarmotPhase.Done, failed = last.failed, unchecked = last.needsCheck)
                }
                last.unansweredFingerprint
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
                null
            }
        if (requestWork == null && reloadPending && current == run) {
            reloadPending = false
            visitJob = null // The visit is over; hand the reread to load() so stop() restarts it if interrupted.
            load()
        }
        return unanswered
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
        resuming: Boolean,
    ): FollowAvailabilitySummary {
        var summary = first
        var rounds = 0
        var cancelled = 0
        var throttledMillis = 0L
        var gaveUp = false
        while (!gaveUp && followAvailabilityWantsRound(summary, rounds, retryFirstFailure = !resuming)) {
            val status = refreshOnce(current, sessionStart)
            when (status.phase) {
                FollowAvailabilityRefreshPhaseFfi.THROTTLED -> {
                    gaveUp = throttledMillis >= timing.throttleBudgetMillis
                    if (!gaveUp) {
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Waiting) }
                        delay(timing.throttleRetryMillis)
                        throttledMillis += timing.throttleRetryMillis
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Checking) }
                    }
                }
                FollowAvailabilityRefreshPhaseFfi.FAILED -> {
                    publishQuietly(current, sessionStart, FriendsOnMarmotPhase.Checking)
                    throw FollowAvailabilityRefreshFailed()
                }
                FollowAvailabilityRefreshPhaseFfi.CANCELLED -> {
                    summary = readRound(current, sessionStart)
                    gaveUp = ++cancelled > MAX_CANCELLED_RETRIES
                }
                else -> {
                    rounds++
                    throttledMillis = 0L
                    summary = readRound(current, sessionStart)
                }
            }
        }
        return summary
    }

    /**
     * Awaits one MDK refresh while polling its progress; any prior account cleanup lands first. A thrown failure still
     * publishes the rows MDK committed before it.
     */
    @Suppress("TooGenericExceptionCaught") // Rethrown after the reread.
    private suspend fun refreshOnce(
        current: Long,
        sessionStart: Long,
    ): FollowAvailabilityRefreshStatusFfi {
        cleanup.awaitPending()
        checkCurrentRun(current)
        val refresh = InFlightRefresh(baseline = reader.status().operationId)
        currentCoroutineContext().ensureActive() // A visit that ended during the status read never begins a refresh.
        checkCurrentRun(current)
        inFlight = refresh
        var settled = false
        try {
            return coroutineScope {
                val poll = launch { pollRound(current, sessionStart, refresh.baseline) }
                try {
                    reader.refresh()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    publishQuietly(current, sessionStart, FriendsOnMarmotPhase.Checking)
                    settled = true
                    throw failure
                } finally {
                    poll.cancel()
                }
            }.also { settled = true }
        } finally {
            if (inFlight === refresh) {
                inFlight = null
                // Cancellation of the host await may leave the native refresh running.
                if (!settled) scheduleRefreshCancellation(refresh)
            }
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
        while (current == run && currentAccount()) {
            delay(timing.pollMillis)
            if (current != run || !currentAccount()) break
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

    /** Captures the context needed by the receipt from the same rows used to decide whether another round is needed. */
    private suspend fun readRound(
        current: Long,
        sessionStart: Long,
    ): FollowAvailabilitySummary =
        readAndPublish(
            current,
            sessionStart,
            FriendsOnMarmotPhase.Checking,
            captureUnanswered = requestWork != null,
        )

    /** Reads every row and summarizes availability off-main, publishing counts on the caller's dispatcher. */
    private suspend fun readAndPublish(
        current: Long,
        sessionStart: Long,
        phase: FriendsOnMarmotPhase?,
        captureUnanswered: Boolean = false,
    ): FollowAvailabilitySummary {
        checkCurrentRun(current)
        val ticket = readyPeople?.startRead()
        val summary =
            withContext(computeDispatcher) {
                summarizeFollowAvailability(
                    reader.pageAll(),
                    sessionStart,
                    retainExpiredNegativesAtSec = nowSeconds(),
                    captureUnanswered = captureUnanswered,
                )
            }
        if (ticket != null && current == run && currentAccount()) readyPeople?.publish(ticket, summary.readyIds)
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

    /** Stops new availability reads when a visit loses its account or setup authorization. */
    private fun checkCurrentRun(current: Long) {
        check(current == run && currentAccount()) { "Follow availability visit is no longer authorized" }
    }

    /** Applies [transform] only while [current] is still the live run, so stale and post-stop results are dropped. */
    private fun update(
        current: Long,
        transform: (FriendsOnMarmotState) -> FriendsOnMarmotState,
    ) {
        if (current == run && currentAccount()) mutableState.update(transform)
    }

    private fun scheduleRefreshCancellation(refresh: InFlightRefresh) {
        cleanup.enqueue { cancelNativeRefresh(refresh.baseline) }
    }

    /**
     * Cancels a retired owner's refresh. MDK may not have admitted it yet, so this polls briefly until the refresh is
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

    private class SetupDeferred : CancellationException("Follow availability is waiting for account setup")

    private class InFlightRefresh(
        val baseline: ULong?,
    )
}

/** A reopened failed request uses the normal retry message without persisting exception details. */
private fun savedCheckError() =
    privacySafeErrorPresentation(
        "FOLLOW_AVAILABILITY",
        FollowAvailabilityRefreshFailed(),
        AppText.Resource(R.string.friends_on_marmot_error),
    )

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
