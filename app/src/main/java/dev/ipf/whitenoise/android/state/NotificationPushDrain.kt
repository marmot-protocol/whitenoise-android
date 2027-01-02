package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Arms the drain before startup so a fast notification cannot be missed.
 * Failed catch-up throws for one-shot service supervision. Keep connected mode preserves
 * its healthy receiver and leaves the durable wake for later catch-up instead.
 *
 * Returns true at the first candidate. Returns false once a catch-up started for this wake drains with no
 * candidate (#4325), or when [timeoutMs] passes first, which covers a withheld or lost marker. False never
 * indicates receiver or fetch failure.
 */
internal suspend fun awaitNotificationPushDrain(
    sequenceBeforeStart: Long,
    notificationDrainSignals: Flow<Long>,
    timeoutMs: Long,
    startRuntime: suspend () -> Boolean,
    keepConnected: () -> Boolean,
    catchUpDrains: CatchUpDrainMarkers = CatchUpDrainMarkers(),
): Boolean =
    coroutineScope {
        val catchUpsBeforeStart = catchUpDrains.startSequence()
        val drain =
            async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(timeoutMs) {
                    val candidate =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            notificationDrainSignals.first { it > sequenceBeforeStart }
                            true
                        }
                    val quiet =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            catchUpDrains.awaitDrainedAfter(catchUpsBeforeStart)
                            false
                        }
                    try {
                        select {
                            candidate.onAwait { it }
                            quiet.onAwait { it }
                        }
                    } finally {
                        candidate.cancel()
                        quiet.cancel()
                    }
                } ?: false
            }
        val catchUpSucceeded = startRuntime()
        check(catchUpSucceeded || keepConnected()) { "push wake account catch-up incomplete" }
        drain.await()
    }
