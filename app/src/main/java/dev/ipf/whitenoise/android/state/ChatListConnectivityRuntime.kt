package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NotificationCatchUpWindow
import dev.ipf.whitenoise.android.ui.chats.relaysConnectedOnNetworkChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal const val CATCH_UP_MAX_SUPERSEDED_REPLACEMENTS = 3

data class ConnectivitySignals(
    val hasValidatedInternet: Boolean = false,
    val relaysConnected: Boolean = true,
    val hasActiveNetwork: Boolean = false,
    val defaultNetworkIsVpn: Boolean = false,
    val hasPhysicalInternetNetwork: Boolean = true,
    val activeNetworkHasCaptivePortal: Boolean = false,
    val validationLostOnActiveNetwork: Boolean = false,
    val relayHealthObserved: Boolean = false,
    val relayTotalCount: Int = 0,
    val relayConnectedCount: Int = 0,
    /** The device has reported its default network at least once; until then nothing is known about the route. */
    val networkObserved: Boolean = false,
) {
    /** Foreground requests can work when the OS validation endpoint is blocked. */
    val hasAppNetwork: Boolean get() = hasActiveNetwork

    /** True when the default route has a real upstream rather than a VPN stranded without physical internet. */
    val hasUsableRoute: Boolean get() = hasActiveNetwork && (!defaultNetworkIsVpn || hasPhysicalInternetNetwork)

    /**
     * The device itself reports that no route can carry traffic: no default network, or a VPN with nothing under
     * it. Never true before the first report, so work that waits on it cannot wait on a default value.
     */
    val routeLost: Boolean get() = networkObserved && !hasUsableRoute

    /** True only after a fresh relay snapshot on the current usable route observed at least one connected relay. */
    val relaysConfirmedConnected: Boolean get() = hasUsableRoute && relayHealthObserved && relayConnectedCount > 0

    /** True when a fresh relay snapshot on the current usable route observed configured/pool relays with none up. */
    val relaysConfirmedDisconnected: Boolean
        get() = hasUsableRoute && relayHealthObserved && relayTotalCount > 0 && relayConnectedCount == 0

    /**
     * Positive OS-confirmed offline state without timers. Connected relays always veto captive-portal or
     * validation-loss flags so privacy ROMs with blocked OS probes never falsely report Offline while working.
     */
    val hasConfirmedNoInternet: Boolean
        get() =
            !hasUsableRoute ||
                (!relaysConfirmedConnected && (activeNetworkHasCaptivePortal || validationLostOnActiveNetwork))
}

internal class ConnectivitySignalOwner {
    private val mutableSignals = MutableStateFlow(ConnectivitySignals())
    val signals: StateFlow<ConnectivitySignals> = mutableSignals.asStateFlow()
    private val networkLifetime = StalenessGuard()
    private val relayHealthLifetime = StalenessGuard()
    private val lock = Any()

    /** Captures the network identity that an asynchronous probe is validating. */
    fun captureNetworkGeneration(): Long = networkLifetime.capture()

    /** Captures the relay-health fence for in-flight relay-pool reads. */
    fun captureRelayHealthGeneration(): Long = relayHealthLifetime.capture()

    /** Reports whether a captured probe still belongs to the active network identity. */
    fun isNetworkGenerationCurrent(captured: Long): Boolean = networkLifetime.isCurrent(captured)

    /** Publishes validation/foreground-route changes and invalidates stale network probes. */
    @Suppress("LongParameterList") // Atomic snapshot update across independent OS/transport flags.
    fun update(
        hasValidatedInternet: Boolean? = null,
        relaysConnected: Boolean? = null,
        hasActiveNetwork: Boolean? = null,
        defaultNetworkIsVpn: Boolean? = null,
        hasPhysicalInternetNetwork: Boolean? = null,
        activeNetworkHasCaptivePortal: Boolean? = null,
        validationLostOnActiveNetwork: Boolean? = null,
    ) {
        synchronized(lock) {
            val current = mutableSignals.value
            val updated =
                current.copy(
                    hasValidatedInternet = hasValidatedInternet ?: current.hasValidatedInternet,
                    hasActiveNetwork = hasActiveNetwork ?: current.hasActiveNetwork,
                    defaultNetworkIsVpn = defaultNetworkIsVpn ?: current.defaultNetworkIsVpn,
                    hasPhysicalInternetNetwork = hasPhysicalInternetNetwork ?: current.hasPhysicalInternetNetwork,
                    activeNetworkHasCaptivePortal =
                        activeNetworkHasCaptivePortal ?: current.activeNetworkHasCaptivePortal,
                    validationLostOnActiveNetwork =
                        validationLostOnActiveNetwork ?: current.validationLostOnActiveNetwork,
                    networkObserved = current.networkObserved || hasActiveNetwork != null,
                )
            if (routeInputsChanged(current, updated)) {
                networkLifetime.advance()
                relayHealthLifetime.advance()
            }
            val nextUsableRoute = updated.hasUsableRoute
            mutableSignals.value =
                updated.copy(
                    relayHealthObserved = nextUsableRoute && current.relayHealthObserved,
                    relayConnectedCount = if (nextUsableRoute) current.relayConnectedCount else 0,
                    relaysConnected =
                        relaysConnectedOnNetworkChange(
                            isOnline = nextUsableRoute,
                            cached = relaysConnected ?: current.relaysConnected,
                        ),
                )
        }
    }

    /** Reports whether route or validation flags changed in a way that invalidates in-flight probes. */
    private fun routeInputsChanged(
        previous: ConnectivitySignals,
        next: ConnectivitySignals,
    ): Boolean =
        previous.hasValidatedInternet != next.hasValidatedInternet ||
            previous.hasActiveNetwork != next.hasActiveNetwork ||
            previous.hasUsableRoute != next.hasUsableRoute

    /** Records a fresh relay-health sample atomically if [expectedGeneration] is still current. */
    fun updateRelayHealth(
        connectedRelays: Int,
        totalRelays: Int,
        relaysConnected: Boolean,
        expectedGeneration: Long? = null,
    ) {
        synchronized(lock) {
            if (expectedGeneration != null && !relayHealthLifetime.isCurrent(expectedGeneration)) return
            val current = mutableSignals.value
            val usableRoute = current.hasUsableRoute
            mutableSignals.value =
                current.copy(
                    relayHealthObserved = usableRoute,
                    relayTotalCount = totalRelays.coerceAtLeast(0),
                    relayConnectedCount = if (usableRoute) connectedRelays.coerceAtLeast(0) else 0,
                    relaysConnected = relaysConnectedOnNetworkChange(isOnline = usableRoute, cached = relaysConnected),
                )
        }
    }

    /** Invalidates probes after a network callback reports a different network identity. */
    fun noteNetworkIdentityChange() {
        synchronized(lock) {
            networkLifetime.advance()
            relayHealthLifetime.advance()
            mutableSignals.value = mutableSignals.value.copy(relayHealthObserved = false)
        }
    }

    /** Clears observed relay health and advances the relay-probe fence across runtime replacement or backgrounding. */
    fun invalidateRelayHealth() {
        synchronized(lock) {
            relayHealthLifetime.advance()
            mutableSignals.value =
                mutableSignals.value.copy(
                    relayHealthObserved = false,
                    relayConnectedCount = 0,
                    relaysConnected = false,
                )
        }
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

    /** Runs one request, releases [running] before completing waiters, and starts any queued successor. */
    private fun start(request: Request) {
        val startSequence =
            synchronized(lock) {
                newestStartSequence += 1L
                newestStartSequence.also { request.startSequence = it }
            }
        catchUpWindow?.open()
        val job =
            scope.launch {
                val outcome = runCatchingCancellable { request.block() }
                val successor = releaseRunningAndTakeSuccessor(request)
                outcome
                    .onSuccess { succeeded ->
                        request.result.complete(
                            AccountCatchUpResult(
                                if (succeeded) AccountCatchUpOutcome.Succeeded else AccountCatchUpOutcome.Failed,
                                startSequence = startSequence,
                                key = request.key,
                            ),
                        )
                    }.onFailure { request.result.completeExceptionally(it) }
                successor?.let(::start)
            }
        job.invokeOnCompletion { cause -> finish(request, cause) }
    }

    /** Atomically releases [request] from [running] and returns any queued successor once. */
    private fun releaseRunningAndTakeSuccessor(request: Request): Request? {
        var released = false
        val successor =
            synchronized(lock) {
                if (running !== request) return@synchronized null
                released = true
                pending.also {
                    running = it
                    pending = null
                }
            }
        if (released) catchUpWindow?.close()
        return successor
    }

    /** Completes cancellation and starts the successor outside the coordinator lock if still running. */
    private fun finish(
        request: Request,
        cause: Throwable?,
    ) {
        val successor = releaseRunningAndTakeSuccessor(request)
        if (cause != null && !request.result.isCompleted) {
            request.result.completeExceptionally(cause)
        }
        successor?.let(::start)
    }
}
