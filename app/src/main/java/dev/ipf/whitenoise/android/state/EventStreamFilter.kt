package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Reads [next] on [dispatcher] until an event satisfies [matches], then returns it, or null when the stream ends.
 * The runtime event stream carries every group's traffic, so a collector that wants a rare variant filters here:
 * discarded events never resume the caller's (usually Main) dispatcher. [matches] runs off the caller's thread and
 * must be cheap and free of UI state.
 */
internal suspend fun nextMatchingEvent(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    matches: (MarmotEventFfi) -> Boolean,
    next: suspend () -> MarmotEventFfi?,
): MarmotEventFfi? =
    withContext(dispatcher) {
        var event = next()
        while (event != null && !matches(event)) {
            ensureActive()
            event = next()
        }
        event
    }
