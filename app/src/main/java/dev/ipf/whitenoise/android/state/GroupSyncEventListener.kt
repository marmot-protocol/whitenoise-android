package dev.ipf.whitenoise.android.state

import androidx.annotation.VisibleForTesting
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

/**
 * Subscribes separately from the notification listener because that listener stops during an account wipe.
 * The other accounts keep running, and MDK sends each stall escalation once with no replay.
 */
internal class GroupSyncEventListener(
    private val onEvent: (MarmotEventFfi) -> Unit,
    private val onRuntimeClosed: () -> Unit,
) {
    // The bootstrap runtime owner serializes start and close, including failed starts.
    private var job: Job? = null

    /** Opens the receiver on the native dispatcher before the runtime starts its account workers. */
    suspend fun start(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        onEventObserver: (MarmotEventFfi) -> Unit = {},
        subscribe: () -> RuntimeEventStream,
    ) {
        withContext(dispatcher) {
            // Attach before Marmot.start(): the stream does not replay a missed stall escalation.
            job =
                scope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                    collectEvents(onEventObserver, subscribe)
                }
        }
    }

    /** Releases the native receiver and its sync facts before discarding a failed runtime. */
    suspend fun close() {
        job?.cancelAndJoin()
        job = null
        onRuntimeClosed()
    }

    private suspend fun collectEvents(
        onEventObserver: (MarmotEventFfi) -> Unit,
        subscribe: () -> RuntimeEventStream,
    ) {
        var retryDelay = retryInitialMillis
        while (currentCoroutineContext().isActive) {
            runCatchingCancellable {
                val stream = subscribe()
                try {
                    while (currentCoroutineContext().isActive) {
                        val event = stream.next() ?: break
                        retryDelay = retryInitialMillis
                        onEvent(event)
                        onEventObserver(event)
                    }
                } finally {
                    stream.destroy()
                }
            }.onFailure { appStateDebug(it) { "chat sync event stream failed" } }
            delay(retryDelay)
            retryDelay = nextRetryBackoffMillis(retryDelay, EVENT_RETRY_MAX_MS)
        }
    }

    internal companion object {
        /** The first wait before a closed stream is opened again. Production never changes it; a reopen test does. */
        @Volatile
        @set:VisibleForTesting
        var retryInitialMillis: Long = EVENT_RETRY_INITIAL_MS
    }
}

/** Starts watching [runtime] from the process scope shared by background work. */
internal suspend fun WhiteNoiseAppState.startGroupSyncEvents(runtime: MarmotInterface) =
    runtimeMirrors.groupSync.events.start(
        notificationScope,
        notificationDispatcher,
        onEventObserver = { event ->
            invalidateShortcutWarmCacheForEvent(event)
            discardOutdatedFirstList(event)
            refreshSmartFolderSummaryForEvent(event)
            noteOffWindowChatEvent(event)
            noteAgentItems(event)
        },
    ) {
        // Nothing repeats what came in before this stream was open. Events that MarmotKit drops from an open stream,
        // because the app fell too far behind, are not noticed here.
        runtime.subscribeEvents().asRuntimeEventStream().also { runtimeMirrors.agentHistoryScans.missedEvents() }
    }
