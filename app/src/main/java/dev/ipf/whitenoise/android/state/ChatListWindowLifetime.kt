package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.whitenoise.android.notifications.NotificationCatchUpWindow
import dev.ipf.whitenoise.android.ui.chats.relaysConnectedOnNetworkChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Keeps retired wrappers alive until admitted native calls have returned or been cancelled. [K] names a window. */
internal class ChatListWindowLifetime<K>(
    private val handles: Map<K, ChatListWindowHandle>,
) {
    /** Also guards the owning set's cursors and installed frames, so retirement rejects publication atomically. */
    val lock = Any()
    private var retired = false
    private var activeCalls = 0
    private var releaseClaimed = false
    private val receivers = mutableSetOf<Job>()
    private val released = CompletableDeferred<Unit>()

    val closed: Boolean get() = synchronized(lock) { retired }

    /** Registers a lazy receive worker before it can dispatch a native wait. */
    fun registerReceiver(job: Job): Boolean =
        synchronized(lock) {
            if (retired || job.isCompleted) return@synchronized false
            receivers.add(job)
        }

    /** Removes even a worker cancelled before its coroutine body started. */
    fun unregisterReceiver(job: Job) {
        synchronized(lock) { receivers.remove(job) }
    }

    /** Must run on IO: admission immediately precedes invocation, with no dispatcher hop between them. */
    suspend fun <T> withHandle(
        key: K,
        block: suspend (ChatListWindowHandle) -> T,
    ): T? {
        val handle =
            synchronized(lock) {
                if (retired) return@synchronized null
                handles[key]?.also { activeCalls++ }
            } ?: return null
        return try {
            block(handle)
        } finally {
            val release =
                synchronized(lock) {
                    activeCalls--
                    claimReleaseIfIdle()
                }
            if (release) releaseHandles()
        }
    }

    /**
     * Rejects new calls immediately and cancels only receive workers, without waiting for a command mutex.
     * Native destruction finishes asynchronously after admitted calls; use [awaitReleased] to observe it.
     */
    fun close() {
        val (jobs, release) =
            synchronized(lock) {
                if (retired) return
                retired = true
                receivers.toList() to claimReleaseIfIdle()
            }
        jobs.forEach { it.cancel() }
        if (release) releaseHandles()
    }

    /** Completes after every native close has been attempted; useful when teardown must be observed. */
    suspend fun awaitReleased() = released.await()

    /** Called only under [lock]; claiming once also fences concurrent close/finally paths. */
    private fun claimReleaseIfIdle(): Boolean {
        if (!retired || activeCalls != 0 || releaseClaimed) return false
        releaseClaimed = true
        return true
    }

    private fun releaseHandles() {
        // A finite cleanup job outlives cancelled receivers, never blocks the UI, and cannot admit new work.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handles.values.forEach { handle -> runCatching { handle.close() } }
            } finally {
                released.complete(Unit)
            }
        }
    }
}

/** Requires the complete initial replacement promised by an open chat-list window. */
internal fun ChatListWindowSnapshotFfi?.requireChatListWindowSnapshot(): ChatListWindowSnapshotFfi =
    this ?: throw CancellationException("Chat-list window closed before snapshot")

/**
 * Orders complete replacements from one native chat-list window. Command results and their stream
 * echoes may arrive in either order, so an equal or older sequence is ignored; a different
 * subscription generation belongs to a replacement handle and requires reopening.
 */
internal class ChatListWindowCursor(
    initial: ChatListWindowSnapshotFfi,
) {
    private val generation = initial.subscriptionGeneration

    /** Sequence of the newest installed replacement, the value every window command must quote. */
    var sequence: ULong = initial.sequence
        private set

    /** True when the replacement cannot belong to the currently owned native handle. */
    fun requiresReopen(update: ChatListWindowSnapshotFfi): Boolean = update.subscriptionGeneration != generation

    /** Accepts only a newer replacement from the same generation. */
    fun accept(update: ChatListWindowSnapshotFfi): Boolean {
        if (requiresReopen(update) || update.sequence <= sequence) return false
        sequence = update.sequence
        return true
    }
}

internal const val CATCH_UP_MAX_SUPERSEDED_REPLACEMENTS = 3

data class ConnectivitySignals(
    val hasValidatedInternet: Boolean = false,
    val relaysConnected: Boolean = true,
    val hasActiveNetwork: Boolean = false,
) {
    /** Foreground requests can work when the OS validation endpoint is blocked. */
    val hasAppNetwork: Boolean get() = hasActiveNetwork
}

internal class ConnectivitySignalOwner {
    private val mutableSignals = MutableStateFlow(ConnectivitySignals())
    val signals: StateFlow<ConnectivitySignals> = mutableSignals.asStateFlow()
    private val networkLifetime = StalenessGuard()
    private val lock = Any()

    /** Captures the network identity that an asynchronous probe is validating. */
    fun captureNetworkGeneration(): Long = networkLifetime.capture()

    /** Reports whether a captured probe still belongs to the active network identity. */
    fun isNetworkGenerationCurrent(captured: Long): Boolean = networkLifetime.isCurrent(captured)

    /** Publishes validation/foreground-route changes and invalidates stale network probes. */
    fun update(
        hasValidatedInternet: Boolean? = null,
        relaysConnected: Boolean? = null,
        hasActiveNetwork: Boolean? = null,
    ) {
        synchronized(lock) {
            val current = mutableSignals.value
            val nextHasValidatedInternet = hasValidatedInternet ?: current.hasValidatedInternet
            val nextHasActiveNetwork = hasActiveNetwork ?: current.hasActiveNetwork
            if (nextHasValidatedInternet != current.hasValidatedInternet ||
                nextHasActiveNetwork != current.hasActiveNetwork
            ) {
                networkLifetime.advance()
            }
            mutableSignals.value =
                current.copy(
                    hasValidatedInternet = nextHasValidatedInternet,
                    hasActiveNetwork = nextHasActiveNetwork,
                    relaysConnected =
                        relaysConnectedOnNetworkChange(
                            isOnline = nextHasActiveNetwork,
                            cached = relaysConnected ?: current.relaysConnected,
                        ),
                )
        }
    }

    /** Invalidates probes after a network callback reports a different network identity. */
    fun noteNetworkIdentityChange() {
        networkLifetime.advance()
    }
}

internal data class AccountCatchUpKey(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val networkGeneration: Long,
)

/** Distinguishes executed catch-up work from a queued request coalesced away. */
internal enum class AccountCatchUpOutcome {
    Succeeded,
    Failed,
    Superseded,
}

/** Result of one catch-up request; superseded requests never reached native work. */
internal data class AccountCatchUpResult(
    val outcome: AccountCatchUpOutcome,
    val startSequence: Long? = null,
    val key: AccountCatchUpKey? = null,
) {
    /** True only when the request executed successfully rather than failing or being coalesced. */
    val succeeded: Boolean
        get() = outcome == AccountCatchUpOutcome.Succeeded
}

/**
 * Follows coalesced catch-up work up to a finite replacement budget.
 * Exhaustion becomes a retryable failure so callers yield to their outer backoff policy.
 */
internal suspend fun awaitCatchUpAfterSupersession(
    initial: AccountCatchUpResult,
    maxSupersededReplacements: Int = CATCH_UP_MAX_SUPERSEDED_REPLACEMENTS,
    launchReplacement: suspend () -> AccountCatchUpResult,
): AccountCatchUpResult {
    require(maxSupersededReplacements >= 0) { "maxSupersededReplacements cannot be negative" }
    var result = initial
    repeat(maxSupersededReplacements) {
        if (result.outcome != AccountCatchUpOutcome.Superseded) return result
        result = launchReplacement()
    }
    return if (result.outcome == AccountCatchUpOutcome.Superseded) {
        AccountCatchUpResult(AccountCatchUpOutcome.Failed)
    } else {
        result
    }
}

/**
 * Awaits executed work that began after an external trigger and acknowledges
 * that trigger only after the fresh work succeeds. Coalescing is followed
 * within a finite budget before returning a retryable failure.
 */
internal suspend fun runCatchUpAfterTrigger(
    observedStartSequence: Long,
    launchAfter: (Long) -> Deferred<AccountCatchUpResult>,
    onSucceeded: suspend (AccountCatchUpResult) -> Boolean,
    maxSupersededReplacements: Int = CATCH_UP_MAX_SUPERSEDED_REPLACEMENTS,
): AccountCatchUpResult {
    val result =
        awaitCatchUpAfterSupersession(
            initial = launchAfter(observedStartSequence).await(),
            maxSupersededReplacements = maxSupersededReplacements,
            launchReplacement = { launchAfter(observedStartSequence).await() },
        )
    if (result.succeeded && result.startSequence?.let { it > observedStartSequence } == true) {
        if (!onSucceeded(result)) return result.copy(outcome = AccountCatchUpOutcome.Failed)
    }
    return result
}

/**
 * Serializes process-wide native catch-up while coalescing queued successors. Each executed request
 * opens [catchUpWindow] for its duration, so first posts can tell a draining backlog from live traffic.
 */
internal class AccountCatchUpCoordinator(
    private val scope: CoroutineScope,
    private val catchUpWindow: NotificationCatchUpWindow? = null,
) {
    private data class Request(
        val key: AccountCatchUpKey,
        val result: CompletableDeferred<AccountCatchUpResult>,
        val block: suspend () -> Boolean,
        var startSequence: Long? = null,
    ) {
        /** Reports whether this request is guaranteed to start after an observed trigger. */
        fun startsAfter(sequence: Long): Boolean = startSequence?.let { it > sequence } ?: true
    }

    private var running: Request? = null
    private var pending: Request? = null
    private var newestStartSequence = 0L
    private val lock = Any()

    /** Captures the latest native-work start for ordering a later external trigger. */
    fun captureStartSequence(): Long = synchronized(lock) { newestStartSequence }

    /**
     * Shares an exact in-flight request, otherwise retains only the newest
     * successor and starts it after the current native call has settled.
     */
    fun launch(
        key: AccountCatchUpKey,
        block: suspend () -> Boolean,
    ): Deferred<AccountCatchUpResult> = launch(key, mustStartAfter = null, block)

    /** Shares only work that will start after [sequence], otherwise queues a successor. */
    fun launchAfter(
        sequence: Long,
        key: AccountCatchUpKey,
        block: suspend () -> Boolean,
    ): Deferred<AccountCatchUpResult> = launch(key, mustStartAfter = sequence, block)

    /** Shares eligible work or atomically replaces the single queued successor. */
    private fun launch(
        key: AccountCatchUpKey,
        mustStartAfter: Long?,
        block: suspend () -> Boolean,
    ): Deferred<AccountCatchUpResult> {
        var requestToStart: Request? = null
        var superseded: Request? = null
        val result =
            synchronized(lock) {
                running
                    ?.takeIf { request ->
                        request.key == key &&
                            (mustStartAfter == null || request.startsAfter(mustStartAfter))
                    }?.result
                    ?: pending?.takeIf { it.key == key }?.result
                    ?: Request(key, CompletableDeferred(), block)
                        .also { request ->
                            if (running == null) {
                                running = request
                                requestToStart = request
                            } else {
                                superseded = pending
                                pending = request
                            }
                        }.result
            }
        superseded?.result?.complete(AccountCatchUpResult(AccountCatchUpOutcome.Superseded))
        requestToStart?.let(::start)
        return result
    }

    /** Runs one request and hands ownership directly to the newest successor. */
    private fun start(request: Request) {
        val startSequence =
            synchronized(lock) {
                newestStartSequence += 1L
                newestStartSequence.also { request.startSequence = it }
            }
        catchUpWindow?.open()
        val job =
            scope.launch {
                runCatchingCancellable { request.block() }
                    .onSuccess { succeeded ->
                        request.result.complete(
                            AccountCatchUpResult(
                                if (succeeded) AccountCatchUpOutcome.Succeeded else AccountCatchUpOutcome.Failed,
                                startSequence = startSequence,
                                key = request.key,
                            ),
                        )
                    }.onFailure { request.result.completeExceptionally(it) }
            }
        job.invokeOnCompletion { cause -> finish(request, cause) }
    }

    /** Completes cancellation and starts the successor outside the coordinator lock. */
    private fun finish(
        request: Request,
        cause: Throwable?,
    ) {
        catchUpWindow?.close()
        if (cause != null && !request.result.isCompleted) {
            request.result.completeExceptionally(cause)
        }
        val successor =
            synchronized(lock) {
                if (running !== request) return@synchronized null
                pending.also {
                    running = it
                    pending = null
                }
            }
        successor?.let(::start)
    }
}
