package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationSubscriptionEventFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Pairs each account catch-up with the drain marker MDK sends once the notification subscription has resolved
 * every event of that pass (mdk#4207), so a push wake that yields no notification can end early (#4325).
 *
 * An ID only counts on the runtime that issued it, and only for a catch-up that started after the waiter looked,
 * so a late marker from an older pass or runtime never releases a newer wake. MDK withholds a marker when the
 * subscription could not see the whole pass, so every waiter keeps its own bounded timeout.
 */
internal class CatchUpDrainMarkers {
    private data class Mark(
        val runtime: Int,
        val catchUpId: ULong,
    )

    private data class Issued(
        val startSequence: Long,
        val mark: Mark,
    )

    private data class State(
        val started: Long = 0L,
        val issued: List<Issued> = emptyList(),
        val drained: List<Mark> = emptyList(),
    )

    private val state = MutableStateFlow(State())

    /** The sequence of the latest catch-up start, read before a wake so only later catch-ups count. */
    fun startSequence(): Long = state.value.started

    /** Marks the start of one catch-up and returns its sequence. */
    fun beginCatchUp(): Long {
        var sequence = 0L
        state.update { current -> current.copy(started = current.started + 1).also { sequence = it.started } }
        return sequence
    }

    /** Records the ID MDK returned for the catch-up that began at [startSequence] on [runtime]. */
    fun issued(
        startSequence: Long,
        runtime: MarmotInterface,
        catchUpId: ULong,
    ) = state.update { current ->
        val entry = Issued(startSequence, Mark(System.identityHashCode(runtime), catchUpId))
        current.copy(issued = (current.issued + entry).takeLast(RETAINED))
    }

    /** Records that MDK's subscription on [runtime] has delivered every event of catch-up [catchUpId]. */
    fun drained(
        runtime: MarmotInterface,
        catchUpId: ULong,
    ) = state.update { current ->
        current.copy(drained = (current.drained + Mark(System.identityHashCode(runtime), catchUpId)).takeLast(RETAINED))
    }

    /** Suspends until a catch-up that started after [afterStartSequence] has drained. The caller bounds the wait. */
    suspend fun awaitDrainedAfter(afterStartSequence: Long) {
        state.first { current ->
            current.issued.any { it.startSequence > afterStartSequence && it.mark in current.drained }
        }
    }

    private companion object {
        /** Enough for the few catch-ups that can overlap one wake, while old runtimes' IDs age out. */
        const val RETAINED = 16
    }
}

/**
 * Reads the subscription up to its next notification candidate, recording each drain marker on the way. Returns
 * null when the stream ends.
 */
internal suspend fun AppNotificationSubscription.nextCandidate(
    runtime: MarmotInterface,
    drains: CatchUpDrainMarkers,
): NotificationUpdateFfi? {
    while (true) {
        when (val event = nextEvent() ?: return null) {
            is NotificationSubscriptionEventFfi.Notification -> return event.update
            is NotificationSubscriptionEventFfi.DrainedThrough -> drains.drained(runtime, event.catchUpId)
        }
    }
}
