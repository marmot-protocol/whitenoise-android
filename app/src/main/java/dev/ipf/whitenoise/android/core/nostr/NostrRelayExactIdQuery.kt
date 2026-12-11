package dev.ipf.whitenoise.android.core.nostr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.json.JSONObject
import java.io.IOException

/** Extracts the exact event IDs requested by a Nostr `REQ` filter, or empty when the filter is not exact-ID. */
internal fun extractExactRequestedIds(filter: JSONObject): Set<String> =
    filter
        .optJSONArray("ids")
        ?.takeIf { it.length() > 0 }
        ?.let { ids ->
            LinkedHashSet<String>(ids.length()).apply {
                for (index in 0 until ids.length()) {
                    val id = ids.optString(index, "").trim()
                    if (id.isNotEmpty()) add(id)
                }
            }
        }.orEmpty()

/** Configuration for a hedged exact-ID relay query. */
internal data class ExactIdQueryConfig(
    val endpoints: List<String>,
    val requestedIds: Set<String>,
    val eventLimit: Int,
    val hedgeDelayMillis: Long = DEFAULT_EXACT_ID_HEDGE_DELAY_MILLIS,
    val acceptEvent: (NostrEvent) -> Boolean = { true },
)

/**
 * Runs an exact-ID relay query with hedging and early cancellation:
 *  1. Starts with the primary relay only so a fast hit avoids opening sockets to the remaining relays.
 *  2. If the primary finishes without satisfying all [ExactIdQueryConfig.requestedIds] (or exceeds
 *     [ExactIdQueryConfig.hedgeDelayMillis]), fans out to the remaining relays.
 *  3. As soon as every requested ID (or [ExactIdQueryConfig.eventLimit] distinct accepted events)
 *     has arrived, cancels all remaining in-flight or queued relays immediately.
 */
internal suspend fun queryExactIdsWithHedging(
    config: ExactIdQueryConfig,
    queryOne: suspend (String) -> Result<List<NostrEvent>>,
): NostrRelayQueryResult =
    coroutineScope {
        ExactIdQuerySession(
            scope = this,
            config = config,
            queryOne = queryOne,
        ).run()
    }

private class ExactIdQuerySession(
    private val scope: CoroutineScope,
    private val config: ExactIdQueryConfig,
    private val queryOne: suspend (String) -> Result<List<NostrEvent>>,
) {
    private val endpoints = config.endpoints
    private val requestedIds = config.requestedIds
    private val eventLimit = config.eventLimit
    private val hedgeDelayMillis = config.hedgeDelayMillis
    private val acceptEvent = config.acceptEvent
    private val targetCount = minOf(requestedIds.size, eventLimit)
    private val completedEvents = LinkedHashMap<String, NostrEvent>()
    private val results = Channel<Result<List<NostrEvent>>>(Channel.UNLIMITED)
    private val hedgeFired = CompletableDeferred<Unit>()
    private val jobs = mutableListOf<Job>()
    private val failures = mutableListOf<Throwable>()
    private var launchedCount = 0
    private var receivedCount = 0
    private var completedCount = 0

    suspend fun run(): NostrRelayQueryResult {
        launchRelay(endpoints.first())
        val hedgeJob =
            scope.launch {
                delay(hedgeDelayMillis)
                hedgeFired.complete(Unit)
            }
        try {
            collectUntilSatisfied(hedgeJob)
        } finally {
            hedgeJob.cancel()
            jobs.forEach(Job::cancel)
            results.close()
        }
        if (completedCount == 0) {
            throw IOException("Public relay query failed", failures.firstOrNull())
        }
        return NostrRelayQueryResult(
            events = completedEvents.values.toList(),
            completedRelayCount = completedCount,
            failedRelayCount = failures.size,
        )
    }

    private suspend fun collectUntilSatisfied(hedgeJob: Job) {
        while (receivedCount < launchedCount || launchedCount < endpoints.size) {
            val outcome = nextOutcome()
            if (outcome == null) {
                startRemaining(hedgeJob)
                continue
            }
            recordOutcome(outcome)
            if (completedEvents.size >= targetCount) return
            if (launchedCount == 1) startRemaining(hedgeJob)
        }
    }

    private suspend fun nextOutcome(): Result<List<NostrEvent>>? =
        if (launchedCount == 1 && receivedCount == 0) {
            select {
                results.onReceive { it }
                hedgeFired.onAwait { null }
            }
        } else {
            results.receive()
        }

    private fun recordOutcome(outcome: Result<List<NostrEvent>>) {
        receivedCount++
        outcome.fold(
            onSuccess = { events ->
                completedCount++
                events.forEach { event ->
                    if (event.id in requestedIds && acceptEvent(event) && completedEvents.size < eventLimit) {
                        completedEvents.putIfAbsent(event.id, event)
                    }
                }
            },
            onFailure = { failures += it },
        )
    }

    private fun launchRelay(relayUrl: String) {
        launchedCount++
        jobs +=
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                results.trySend(queryOne(relayUrl))
            }
    }

    private fun startRemaining(hedgeJob: Job) {
        if (launchedCount >= endpoints.size) return
        hedgeJob.cancel()
        for (index in launchedCount until endpoints.size) {
            launchRelay(endpoints[index])
        }
    }
}

internal const val DEFAULT_EXACT_ID_HEDGE_DELAY_MILLIS = 250L
