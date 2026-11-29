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
 * Drives one account's People you follow check from MDK's rows. [load] reads the cached rows once for the New message
 * entry. [start] begins a visit: it reads every row, then runs bounded MDK refresh rounds while follows still need a
 * check, polling the rows so partial results appear. [stop] ends the visit, ignores any later result and cancels a
 * running MDK refresh on [cleanupScope], because cancelling the await does not stop MDK's task. Nothing is persisted.
 */
internal class FriendsOnMarmotDiscovery(
    private val reader: FollowAvailabilityReader,
    private val scope: CoroutineScope,
    private val cleanupScope: CoroutineScope,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    private val timing: FriendsOnMarmotTiming = FriendsOnMarmotTiming(),
) {
    private val mutableState = MutableStateFlow(FriendsOnMarmotState())
    val state: StateFlow<FriendsOnMarmotState> = mutableState.asStateFlow()
    private var job: Job? = null
    private var run = 0L
    private var refreshStarted = false
    private var pendingCancel: Job? = null

    /** Reads the cached rows once, network-free, unless a visit or a read already supplied them. */
    @Suppress("TooGenericExceptionCaught") // An unreadable cache only leaves the entry's generic subtitle.
    fun load() {
        if (job?.isActive == true || state.value.loaded) return
        val current = ++run
        job =
            scope.launch {
                try {
                    readAndPublish(current, nowSeconds(), FriendsOnMarmotPhase.Idle)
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
        update(current) {
            val phase = if (it.loaded) FriendsOnMarmotPhase.Checking else FriendsOnMarmotPhase.Loading
            it.copy(phase = phase, failed = 0, error = null)
        }
        job = scope.launch { runVisit(current, sessionStart) }
    }

    /** Ends the visit. The ready rows stay for the entry count; later results are discarded. */
    fun stop() {
        run++
        job?.cancel()
        job = null
        if (refreshStarted) {
            refreshStarted = false
            cancelNativeRefresh()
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
            update(current) { it.copy(phase = FriendsOnMarmotPhase.Done, failed = last.failed) }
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
     * Continues while follows need a check, up to one round per hundred follows plus one. A throttled refresh is
     * retried every few seconds within its budget and is not a round; a cancelled one may retry at once.
     */
    private suspend fun refreshRounds(
        current: Long,
        sessionStart: Long,
        first: FollowAvailabilitySummary,
    ): FollowAvailabilitySummary {
        var summary = first
        var rounds = 0
        var throttledMillis = 0L
        var throttleSpent = false
        while (!throttleSpent && summary.needsCheck > 0 && rounds < followAvailabilityRoundCap(summary.total)) {
            val status = refreshOnce(current, sessionStart)
            when (status.phase) {
                FollowAvailabilityRefreshPhaseFfi.THROTTLED -> {
                    throttleSpent = throttledMillis >= timing.throttleBudgetMillis
                    if (!throttleSpent) {
                        delay(timing.throttleRetryMillis)
                        throttledMillis += timing.throttleRetryMillis
                    }
                }
                FollowAvailabilityRefreshPhaseFfi.FAILED -> error("follow availability refresh failed")
                else -> {
                    rounds++
                    summary = readAndPublish(current, sessionStart, FriendsOnMarmotPhase.Checking)
                    val more = summary.needsCheck > 0 && rounds < followAvailabilityRoundCap(summary.total)
                    if (more && status.phase != FollowAvailabilityRefreshPhaseFfi.CANCELLED) {
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Waiting) }
                        delay(timing.roundGapMillis)
                        update(current) { it.copy(phase = FriendsOnMarmotPhase.Checking) }
                    }
                }
            }
        }
        return summary
    }

    /** Awaits one MDK refresh while polling its committed rows; an earlier visit's cancel lands first. */
    private suspend fun refreshOnce(
        current: Long,
        sessionStart: Long,
    ): FollowAvailabilityRefreshStatusFfi {
        pendingCancel?.join()
        refreshStarted = true
        val status =
            coroutineScope {
                val poll = launch { pollRows(current, sessionStart) }
                try {
                    reader.refresh()
                } finally {
                    poll.cancel()
                }
            }
        if (current == run) refreshStarted = false
        return status
    }

    @Suppress("TooGenericExceptionCaught") // A missed poll is replaced by the next poll or the round's final read.
    private suspend fun pollRows(
        current: Long,
        sessionStart: Long,
    ) {
        while (true) {
            delay(timing.pollMillis)
            try {
                readAndPublish(current, sessionStart, FriendsOnMarmotPhase.Checking)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun readAndPublish(
        current: Long,
        sessionStart: Long,
        phase: FriendsOnMarmotPhase,
    ): FollowAvailabilitySummary {
        val summary = summarizeFollowAvailability(reader.pageAll(), sessionStart)
        update(current) {
            it.copy(
                phase = phase,
                loaded = true,
                total = summary.total,
                checked = summary.total - summary.needsCheck,
                failed = summary.failed,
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

    @Suppress("TooGenericExceptionCaught") // Best-effort: a finished or replaced refresh has nothing to cancel.
    private fun cancelNativeRefresh() {
        val previous = pendingCancel
        pendingCancel =
            cleanupScope.launch {
                previous?.join()
                try {
                    val status = reader.status()
                    val operationId = status.operationId
                    if (status.phase == FollowAvailabilityRefreshPhaseFfi.RUNNING && operationId != null) {
                        reader.cancel(operationId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
    }
}

private const val MILLIS_PER_SECOND = 1_000L
