package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

private const val AGENT_STARTUP_CONTEXT_BUDGET_MILLIS = 1_000L

/** An opening snapshot and the handle whose native revision owns it. */
internal data class InitialTimelineSnapshot(
    val handle: ConversationTimelineSubscriptionHandle,
    val page: TimelinePageFfi?,
)

/**
 * One controller's timeline lifetime, independent of mutation and attachment presentation.
 *
 * Owns startup admission, bounded initial reads, reconnect waits and native handle retirement.
 * Pages still commit through the controller's existing atomic window boundary. Its monitor and
 * active-call mutex are the same authorities used by that boundary and by paging: retiring a
 * timeline cannot close a handle under an admitted page or detach a replacement handle.
 * App-owned mutation commands retain their own lifetime. The existing foreground timer still
 * requests MDK-owned retention sweeps from this read scope; MDK owns their policy and persistence.
 */
@Suppress("TooManyFunctions") // One lifecycle owner exposes admission, reads and retirement to the facade.
internal class ConversationTimelineSession(
    private val onTimelineRetired: () -> Unit,
    private val messageSearchGate: MessageSearchNativeGate = messageSearchNativeGate,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val lock = Any()
    val activeCallMutex = Mutex()
    private val initialSubscriptionRead =
        SingleFlightBoundedInitialResourceRead<ConversationTimelineSubscriptionHandle>(
            closeUnclaimed = ::releaseTimelineHandle,
        )
    private val initialSnapshotRead = SingleFlightBoundedInitialSnapshotRead<TimelinePageFfi?>()
    private val retrySignal = Channel<Unit>(Channel.CONFLATED)
    private var startJob: Job? = null
    private var readStateInitializationJob: Job? = null

    // staleness-exempt: captured subscription-start token, not a counter owner.
    private var lastStartedGeneration: Long? = null
    private var groupSubscription: ConversationGroupStateSubscriptionHandle? = null
    private var handoff: ConversationTimelineHandoff? = null
    var currentScope: CoroutineScope? = null
        private set

    @Volatile
    var timelineSubscription: ConversationTimelineSubscriptionHandle? = null
        private set

    @Volatile
    var accountTeardownRequested = false
        private set

    @Volatile
    var cleared = false
        private set

    /** Admits one start per explicit retry generation; repeated composition calls do no work. */
    fun start(
        generation: Long,
        run: suspend () -> Unit,
    ) {
        val candidate =
            scope.launch(start = CoroutineStart.LAZY) {
                val currentJob = coroutineContext[Job]
                try {
                    run()
                } finally {
                    closeTimeline(timelineSubscription)
                    synchronized(lock) {
                        if (startJob === currentJob) startJob = null
                    }
                }
            }
        val admitted =
            synchronized(lock) {
                val retired = accountTeardownRequested || cleared
                val alreadyStarted = startJob?.isActive == true || lastStartedGeneration == generation
                if (retired || alreadyStarted) {
                    false
                } else {
                    lastStartedGeneration = generation
                    startJob = candidate
                    true
                }
            }
        if (admitted) candidate.start() else candidate.cancel()
    }

    /** Keeps launched read children inside the caller's load-error boundary and clears the retired scope. */
    suspend fun runReadScope(block: suspend CoroutineScope.() -> Unit) =
        coroutineScope {
            synchronized(lock) { currentScope = this }
            try {
                block()
            } finally {
                // Keep readStateInitializationJob tracked until its native call actually completes so visible reads
                // still wait for a canceled initialization during reconnect shutdown (#5641).
                synchronized(lock) { currentScope = null }
            }
        }

    /** Launches background read-state initialization inside the active read scope without overlapping runs. */
    fun launchReadStateInitialization(block: suspend () -> Unit) {
        val readScope =
            synchronized(lock) {
                if (canAdmitReadStateInitialization()) currentScope else null
            } ?: return
        val candidate =
            readScope.launch(start = CoroutineStart.LAZY) {
                block()
            }
        val admitted =
            synchronized(lock) {
                if (!canAdmitReadStateInitialization() || candidate.isCompleted) {
                    false
                } else {
                    readStateInitializationJob = candidate
                    true
                }
            }
        if (admitted) {
            candidate.invokeOnCompletion {
                synchronized(lock) {
                    if (readStateInitializationJob === candidate) readStateInitializationJob = null
                }
            }
            candidate.start()
        } else {
            candidate.cancel()
        }
    }

    /** Whether a new read-state initialization job may be admitted under [lock]. */
    private fun canAdmitReadStateInitialization(): Boolean =
        !accountTeardownRequested &&
            !cleared &&
            readStateInitializationJob?.isCompleted != false

    /**
     * Suspends cancellably until any in-flight initial read-state initialization finishes so visible reads never
     * overtake `initializeChatReadState`, including while a canceled initialization is still returning from MDK
     * during reconnect shutdown (#5641).
     */
    suspend fun awaitReadStateInitialization() {
        while (true) {
            val pending = synchronized(lock) { readStateInitializationJob?.takeIf { !it.isCompleted } } ?: return
            pending.join()
        }
    }

    /** Cancels any in-flight background read-state initialization while keeping it tracked until completion. */
    fun cancelReadStateInitialization() {
        synchronized(lock) { readStateInitializationJob }?.cancel()
    }

    /** Reconnects local projections with the existing backoff and explicit retry signal. */
    suspend fun runReconnectLoop(attempt: suspend () -> Pair<Boolean, Boolean>) {
        var retryDelayMs = LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
        while (coroutineContext.isActive && !accountTeardownRequested) {
            val (shouldExit, connected) = attempt()
            if (shouldExit) return
            if (connected) retryDelayMs = LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
            if (!coroutineContext.isActive || accountTeardownRequested) break
            val userRequestedRetry = withTimeoutOrNull(retryDelayMs) { retrySignal.receive() } != null
            retryDelayMs =
                if (userRequestedRetry) {
                    LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
                } else {
                    nextLiveSubscriptionRetryDelayMillis(retryDelayMs)
                }
        }
    }

    /** Wakes a reconnect wait without starting a second subscription pair. */
    fun retry() {
        retrySignal.trySend(Unit)
    }

    /**
     * Opens once, retaining bounded-read ownership until a late native result can be released. The bounded
     * read runs under [MessageSearchNativeGate]: it starts after any running message search releases the
     * database connection, and no search scan starts until it returns, so an open from search results never
     * spends its budget queued behind a scan.
     */
    suspend fun openTimeline(
        openPinnedConversationSubscription: suspend () -> ConversationTimelineSubscriptionHandle,
    ): ConversationTimelineSubscriptionHandle? {
        val stream = messageSearchGate.read { initialSubscriptionRead.await(openPinnedConversationSubscription) }
        val admitted =
            synchronized(lock) {
                if (accountTeardownRequested || cleared) {
                    false
                } else {
                    timelineSubscription = stream
                    true
                }
            }
        if (admitted) return stream
        releaseTimelineHandle(stream)
        return null
    }

    /** Registers a paired group handle, releasing it immediately if the controller has retired. */
    suspend fun openGroup(
        openPinnedConversationSubscription: suspend () -> ConversationGroupStateSubscriptionHandle,
    ): ConversationGroupStateSubscriptionHandle? {
        val stream = openPinnedConversationSubscription()
        val admitted =
            synchronized(lock) {
                if (accountTeardownRequested || cleared) {
                    false
                } else {
                    groupSubscription = stream
                    true
                }
            }
        if (admitted) return stream
        withContext(NonCancellable + Dispatchers.IO) { runCatching { stream.close() } }
        return null
    }

    /** Bounds each replacement subscription's one-shot snapshot before waiting for live rows. */
    suspend fun snapshot(stream: ConversationTimelineSubscriptionHandle): TimelinePageFfi? =
        initialSnapshotRead.await(
            read = { stream.snapshot() },
        )

    /** Tries one wider snapshot while the original window still owns startup. */
    suspend fun widenInitialTimeline(
        original: InitialTimelineSnapshot,
        openWider: suspend () -> ConversationTimelineSubscriptionHandle,
    ): InitialTimelineSnapshot {
        val openingWindow = original.handle.latestInstalledWindow()
        if (openingWindow == null ||
            openingWindow.page !== original.page ||
            !openingWindow.needsAgentStartupContext()
        ) {
            return original
        }
        val candidate =
            runCatchingException {
                messageSearchGate.tryRead {
                    awaitBoundedInitialResourceRead(
                        budgetMillis = AGENT_STARTUP_CONTEXT_BUDGET_MILLIS,
                        read = { readWiderInitialTimeline(openingWindow, openWider) },
                        closeLate = { opening ->
                            if (opening != null) releaseTimelineHandle(opening.handle)
                        },
                        onTimeout = { throw ConversationInitialLoadTimeoutException() },
                    )
                }
            }.getOrElse { failure ->
                if (failure.isUseAfterEviction()) throw failure
                null
            }
        return if (candidate == null) original else adoptWiderInitialTimeline(original, candidate)
    }

    /** Keeps unclaimed native handles on the worker, including when a snapshot throws. */
    private suspend fun readWiderInitialTimeline(
        original: InstalledConversationWindow,
        openWider: suspend () -> ConversationTimelineSubscriptionHandle,
    ): InitialTimelineSnapshot? {
        val handle = openWider()
        var retain = false
        try {
            val page = handle.snapshot() ?: return null
            val window = handle.latestInstalledWindow()
            retain = window != null && window.page === page && window.addsAgentStartupContextTo(original)
            return if (retain) InitialTimelineSnapshot(handle, page) else null
        } finally {
            if (!retain) {
                withContext(NonCancellable) { releaseTimelineHandle(handle) }
            }
        }
    }

    /** Transfers ownership once and releases whichever window no longer belongs to startup. */
    private suspend fun adoptWiderInitialTimeline(
        original: InitialTimelineSnapshot,
        candidate: InitialTimelineSnapshot,
    ): InitialTimelineSnapshot =
        withContext(NonCancellable) {
            activeCallMutex.withLock {
                val admitted =
                    synchronized(lock) {
                        val ownsOriginal = timelineSubscription === original.handle
                        val originalStillCurrent = original.handle.latestInstalledPage === original.page
                        val retired = accountTeardownRequested || cleared
                        if (retired || !ownsOriginal || !originalStillCurrent) {
                            false
                        } else {
                            timelineSubscription = candidate.handle
                            true
                        }
                    }
                val discarded = if (admitted) original.handle else candidate.handle
                releaseTimelineHandle(discarded)
                if (admitted) candidate else original
            }
        }

    /** Stops future opens after a native-open timeout without cancelling accepted mutations. */
    fun cancelInitialOpen() = initialSubscriptionRead.cancel()

    /** Installs the foreground receipt owner for the current pipeline only. */
    fun installHandoff(current: ConversationTimelineHandoff) {
        synchronized(lock) { handoff = current }
    }

    /** An old pipeline finalizer cannot detach its replacement's foreground receipts. */
    fun retireHandoff(current: ConversationTimelineHandoff) {
        current.close()
        synchronized(lock) { if (handoff === current) handoff = null }
    }

    /** Captures only pages received by this pipeline before the foreground boundary. */
    fun pendingAtForeground(): CompletableDeferred<Boolean>? = synchronized(lock) { handoff?.pendingAtForeground() }

    /** Retires the attempt's paired handles once, including teardown racing its finalizer. */
    suspend fun closeHandles(
        group: ConversationGroupStateSubscriptionHandle?,
        timeline: ConversationTimelineSubscriptionHandle?,
    ) {
        val closeGroup =
            synchronized(lock) {
                if (group != null && groupSubscription === group) {
                    groupSubscription = null
                    true
                } else {
                    false
                }
            }
        if (closeGroup) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { group?.close() } }
        }
        closeTimeline(timeline)
    }

    /** Holds the paging mutex through cancel/close and clears only the installed handle's sidecar. */
    private suspend fun closeTimeline(stream: ConversationTimelineSubscriptionHandle?) {
        if (stream == null) return
        withContext(NonCancellable) {
            activeCallMutex.withLock {
                val close =
                    synchronized(lock) {
                        if (timelineSubscription === stream) {
                            timelineSubscription = null
                            onTimelineRetired()
                            true
                        } else {
                            false
                        }
                    }
                if (close) releaseTimelineHandle(stream)
            }
        }
    }

    /** Releases the runtime window before dropping its FFI handle, even when either step fails. */
    private suspend fun releaseTimelineHandle(handle: ConversationTimelineSubscriptionHandle) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { handle.cancel() }
            runCatching { handle.close() }
        }
    }

    /** Revokes admission before closing handles and awaiting the old start, avoiding self-join. */
    suspend fun closeForAccountTeardown(invalidate: () -> Unit) {
        val (group, timeline, job) =
            synchronized(lock) {
                accountTeardownRequested = true
                invalidate()
                Triple(groupSubscription, timelineSubscription, startJob).also { startJob = null }
            }
        closeHandles(group, timeline)
        if (shouldCancelLiveSubscriptionJob(job, coroutineContext[Job])) job?.cancelAndJoin()
    }

    /** Ends screen reads and receipts; mutation and native operation scopes have different owners. */
    fun dispose(invalidate: () -> Unit) {
        synchronized(lock) {
            cleared = true
            invalidate()
            handoff?.close()
        }
        initialSubscriptionRead.cancel()
        initialSnapshotRead.cancel()
        scope.cancel()
    }
}
