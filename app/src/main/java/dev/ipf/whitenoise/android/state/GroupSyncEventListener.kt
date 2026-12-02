package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val EVENT_RETRY_INITIAL_MS = 1_000L
private const val EVENT_RETRY_MAX_MS = 60_000L

/** Watches the native runtime independently of notification restarts and individual account wipes. */
internal class GroupSyncEventListener(
    private val onEvent: (MarmotEventFfi) -> Unit,
    private val onRuntimeClosed: () -> Unit,
) {
    // The bootstrap runtime owner serializes start and close, including failed starts.
    private var job: Job? = null

    suspend fun start(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        subscribe: () -> RuntimeEventStream,
    ) {
        withContext(dispatcher) {
            // Attach before Marmot.start(): the stream does not replay a missed stall escalation.
            job = scope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) { collectEvents(subscribe) }
        }
    }

    suspend fun close() {
        job?.cancelAndJoin()
        job = null
        onRuntimeClosed()
    }

    private suspend fun collectEvents(subscribe: () -> RuntimeEventStream) {
        var retryDelay = EVENT_RETRY_INITIAL_MS
        while (currentCoroutineContext().isActive) {
            runCatchingCancellable {
                val stream = subscribe()
                try {
                    while (currentCoroutineContext().isActive) {
                        val event = stream.next() ?: break
                        retryDelay = EVENT_RETRY_INITIAL_MS
                        onEvent(event)
                    }
                } finally {
                    stream.destroy()
                }
            }.onFailure { appStateDebug(it) { "chat sync event stream failed" } }
            delay(retryDelay)
            retryDelay = nextRetryBackoffMillis(retryDelay, EVENT_RETRY_MAX_MS)
        }
    }
}

internal suspend fun WhiteNoiseAppState.startGroupSyncEvents(runtime: MarmotInterface) =
    groupSyncStatus.events.start(notificationScope, notificationDispatcher) {
        runtime.subscribeEvents().asRuntimeEventStream()
    }
