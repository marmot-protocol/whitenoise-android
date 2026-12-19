package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class ChatListConnectionPhase(
    val canAcceptReadiness: Boolean,
) {
    Idle(false),
    Validating(true),
    Attempting(true),
    Ready(false),
}

/**
 * Active-account application connectivity owned by [ChatsController].
 *
 * This deliberately does not contain device-wide relay health. A local
 * subscription snapshot and a relay used by another account cannot prove that
 * this account's application path is ready.
 */
@Immutable
internal data class ChatListConnectionState(
    val accountRef: String? = null,
    val runtimeGeneration: Int = -1,
    val bindEpoch: Long = 0L,
    val sessionAttemptId: Long = 0L,
    val evidenceEpoch: Long = 0L,
    val phase: ChatListConnectionPhase = ChatListConnectionPhase.Idle,
    val catchUpBackoffPending: Boolean = false,
)

internal data class ChatListConnectionEvidenceToken(
    val accountRef: String,
    val runtimeGeneration: Int,
    val bindEpoch: Long,
    val sessionAttemptId: Long,
    val evidenceEpoch: Long,
)

private data class ChatListConnectionSessionIdentity(
    val accountRef: String,
    val runtimeGeneration: Int,
    val bindEpoch: Long,
    val sessionAttemptId: Long,
)

internal fun ChatListConnectionState.beginSessionAttempt(
    accountRef: String,
    runtimeGeneration: Int,
    bindEpoch: Long,
): ChatListConnectionState =
    ChatListConnectionState(
        accountRef = accountRef,
        runtimeGeneration = runtimeGeneration,
        bindEpoch = bindEpoch,
        sessionAttemptId = sessionAttemptId + 1L,
        evidenceEpoch = evidenceEpoch + 1L,
        phase = ChatListConnectionPhase.Attempting,
    )

internal fun ChatListConnectionState.beginSubscriptionValidation(
    accountRef: String,
    runtimeGeneration: Int,
    bindEpoch: Long,
): ChatListConnectionState =
    ChatListConnectionState(
        accountRef = accountRef,
        runtimeGeneration = runtimeGeneration,
        bindEpoch = bindEpoch,
        sessionAttemptId = sessionAttemptId + 1L,
        evidenceEpoch = evidenceEpoch + 1L,
        phase = ChatListConnectionPhase.Validating,
    )

internal fun ChatListConnectionState.beginReadinessRefresh(presentAttempt: Boolean): ChatListConnectionState =
    copy(
        evidenceEpoch = evidenceEpoch + 1L,
        phase =
            if (presentAttempt) {
                ChatListConnectionPhase.Attempting
            } else {
                ChatListConnectionPhase.Validating
            },
        catchUpBackoffPending = false,
    )

internal fun ChatListConnectionState.invalidateReadiness(): ChatListConnectionState =
    copy(
        evidenceEpoch = evidenceEpoch + 1L,
        phase = ChatListConnectionPhase.Idle,
        catchUpBackoffPending = false,
    )

internal fun ChatListConnectionState.evidenceTokenOrNull(): ChatListConnectionEvidenceToken? {
    val currentAccountRef = accountRef ?: return null
    return ChatListConnectionEvidenceToken(
        accountRef = currentAccountRef,
        runtimeGeneration = runtimeGeneration,
        bindEpoch = bindEpoch,
        sessionAttemptId = sessionAttemptId,
        evidenceEpoch = evidenceEpoch,
    )
}

internal fun ChatListConnectionState.readyFromCatchUp(token: ChatListConnectionEvidenceToken): ChatListConnectionState =
    if (matches(token) && phase.canAcceptReadiness) {
        copy(phase = ChatListConnectionPhase.Ready, catchUpBackoffPending = false)
    } else {
        this
    }

/** Applies only executed catch-up outcomes; coalesced requests leave readiness unchanged. */
internal fun ChatListConnectionState.applyCatchUpResult(
    token: ChatListConnectionEvidenceToken,
    result: AccountCatchUpResult,
): ChatListConnectionState =
    when (result.outcome) {
        AccountCatchUpOutcome.Succeeded -> readyFromCatchUp(token)
        AccountCatchUpOutcome.Failed -> {
            if (matches(token) && phase.canAcceptReadiness) invalidateReadiness() else this
        }
        AccountCatchUpOutcome.Superseded -> this
    }

internal fun ChatListConnectionState.finishSessionAttempt(
    accountRef: String,
    runtimeGeneration: Int,
    bindEpoch: Long,
    sessionAttemptId: Long,
): ChatListConnectionState {
    val expected = ChatListConnectionSessionIdentity(accountRef, runtimeGeneration, bindEpoch, sessionAttemptId)
    return if (sessionIdentityOrNull() == expected) {
        copy(
            sessionAttemptId = this.sessionAttemptId + 1L,
            evidenceEpoch = evidenceEpoch + 1L,
            phase = ChatListConnectionPhase.Idle,
            catchUpBackoffPending = false,
        )
    } else {
        this
    }
}

private fun ChatListConnectionState.matches(token: ChatListConnectionEvidenceToken): Boolean =
    accountRef == token.accountRef &&
        runtimeGeneration == token.runtimeGeneration &&
        bindEpoch == token.bindEpoch &&
        sessionAttemptId == token.sessionAttemptId &&
        evidenceEpoch == token.evidenceEpoch

private fun ChatListConnectionState.sessionIdentityOrNull(): ChatListConnectionSessionIdentity? =
    accountRef?.let { ChatListConnectionSessionIdentity(it, runtimeGeneration, bindEpoch, sessionAttemptId) }

/**
 * How long one reconnect attempt may show "Catching up…" before the list shows Connected anyway. MDK can keep a route
 * catching up for a long time, and a healthy list must never look stuck (#4753).
 */
internal const val CHAT_LIST_CATCHING_UP_CAP_MS = 30_000L

/** Bounded retry delays when a catch-up fails while relays are connected and recovery is open. */
internal val CONNECTED_CATCH_UP_RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 10_000L, 30_000L)

/** The account and runtime whose reconnect has not yet seen message recovery settle. */
internal data class ChatListPendingRecovery(
    val accountRef: String?,
    val runtimeGeneration: Int,
)

/**
 * Owns observable readiness and stale-result fences. Transport availability is supplied by
 * [hasValidatedInternet] (true when OS has no confirmed offline state) together with
 * [hasConnectedRelays] so unobserved or zero-relay local drains cannot falsely settle recovery.
 */
@Suppress("TooManyFunctions", "LongParameterList") // Cohesive fenced owner with injectable test hooks.
internal class ChatListConnectionOwner(
    private val runtimeGeneration: () -> Int,
    private val hasValidatedInternet: () -> Boolean,
    private val launchCatchUpRequest: () -> Deferred<AccountCatchUpResult>,
    private val hasCurrentSubscriptions: () -> Boolean,
    private val diagnostics: ChatListConnectionDiagnostics? = null,
    private val hasConnectedRelays: () -> Boolean = { true },
    private val connectedRetryDelaysMs: List<Long> = CONNECTED_CATCH_UP_RETRY_DELAYS_MS,
) {
    constructor(
        appState: WhiteNoiseAppState,
        hasCurrentSubscriptions: () -> Boolean,
    ) : this(
        runtimeGeneration = { appState.runtimeGeneration },
        hasValidatedInternet = { !appState.connectivitySignals.value.hasConfirmedNoInternet },
        launchCatchUpRequest = appState::launchCatchUpAccounts,
        hasCurrentSubscriptions = hasCurrentSubscriptions,
        diagnostics = ChatListConnectionDiagnostics(appState::chatListConnectionDiagnosticConfiguration),
        hasConnectedRelays = { appState.connectivitySignals.value.relaysConfirmedConnected },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var readinessJob: Job? = null

    /** True while an active catch-up observation or connected retry job is still running. */
    internal val hasActiveReadinessJob: Boolean get() = readinessJob?.isActive == true
    private var cleared = false
    private var observingConnectedCatchUp = false
    private var connectedRetryAttempt = 0

    var state by mutableStateOf(ChatListConnectionState())
        private set

    /**
     * The reconnect whose message recovery the chat list still shows as catching up. It lives here rather than in the
     * list's composition so leaving the list (Settings) and returning keeps showing it until recovery settles.
     */
    var pendingRecovery: ChatListPendingRecovery? = null

    /** The connection attempt, by evidence epoch, that has shown catching up for [CHAT_LIST_CATCHING_UP_CAP_MS]. */
    var catchingUpCapReached by mutableStateOf<Long?>(null)
        private set
    private var catchingUpCapAttempt: Long? = null
    private var catchingUpCapJob: Job? = null

    /** Starts the current attempt's catching-up cap once; leaving and re-entering catching up keeps the first start. */
    fun startCatchingUpCap() {
        val attempt = state.evidenceEpoch
        if (cleared || catchingUpCapAttempt == attempt) return
        catchingUpCapJob?.cancel()
        catchingUpCapAttempt = attempt
        catchingUpCapJob =
            scope.launch {
                delay(CHAT_LIST_CATCHING_UP_CAP_MS)
                catchingUpCapReached = attempt
            }
    }

    /**
     * Starts a new bind lifetime and clears readiness inherited from the previous account. The evidence epoch keeps
     * counting, so an attempt after the rebind never shares an epoch with one before it and cannot inherit its
     * recovery read or catching-up cap.
     */
    fun reset(
        accountRef: String?,
        bindEpoch: Long,
    ) {
        readinessJob?.cancel()
        observingConnectedCatchUp = false
        connectedRetryAttempt = 0
        catchingUpCapJob?.cancel()
        catchingUpCapAttempt = null
        catchingUpCapReached = null
        diagnostics?.clear()
        state =
            ChatListConnectionState(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration(),
                bindEpoch = bindEpoch,
                evidenceEpoch = state.evidenceEpoch + 1L,
            )
    }

    /** Opens a fenced session attempt for the current runtime and bind lifetime. */
    fun beginSessionAttempt(
        accountRef: String,
        bindEpoch: Long,
    ): ChatListConnectionState {
        readinessJob?.cancel()
        state = state.beginSessionAttempt(accountRef, runtimeGeneration(), bindEpoch)
        diagnostics?.begin(PerformancePhase.CONNECTION_SESSION_ATTEMPT, state)
        return state
    }

    /** Moves a current session attempt into subscription validation. */
    fun beginSubscriptionValidation(
        accountRef: String,
        bindEpoch: Long,
    ): ChatListConnectionState {
        readinessJob?.cancel()
        state = state.beginSubscriptionValidation(accountRef, runtimeGeneration(), bindEpoch)
        diagnostics?.begin(PerformancePhase.CONNECTION_SESSION_VALIDATION, state)
        return state
    }

    /** Observes bounded replacement work while the captured readiness evidence remains current. */
    fun observe(catchUp: Deferred<AccountCatchUpResult>) {
        val token = state.evidenceTokenOrNull() ?: return
        if (!state.phase.canAcceptReadiness) return
        readinessJob?.cancel()
        if (state.catchUpBackoffPending) state = state.copy(catchUpBackoffPending = false)
        val startedWithConnectedRelays = hasConnectedRelays()
        observingConnectedCatchUp = startedWithConnectedRelays
        readinessJob =
            scope.launch {
                val result = awaitReadinessCatchUp(catchUp, token)
                val ownsResult = state.matches(token)
                if (!ownsResult) return@launch
                applyObservedCatchUpOutcome(token, result, startedWithConnectedRelays)
            }
    }

    /**
     * Settles readiness only when the catch-up ran with connected relays (or before any relay drop
     * was observed). Zero-relay local drains keep the attempt open, pre-connect drains that finish
     * after relays came up re-run once over the connected relays, and connected failures retry with
     * bounded backoff while recovery remains active.
     */
    private suspend fun applyObservedCatchUpOutcome(
        token: ChatListConnectionEvidenceToken,
        result: AccountCatchUpResult,
        startedWithConnectedRelays: Boolean,
    ) {
        when (result.outcome) {
            AccountCatchUpOutcome.Succeeded -> applyCatchUpSuccess(token, result, startedWithConnectedRelays)
            AccountCatchUpOutcome.Failed -> applyCatchUpFailure(token, result)
            AccountCatchUpOutcome.Superseded -> {
                observingConnectedCatchUp = false
                diagnostics?.event(PerformancePhase.CONNECTION_CATCH_UP_SUPERSEDED, state)
            }
        }
    }

    /** Applies a succeeded catch-up outcome only when relays were confirmed connected throughout. */
    private fun applyCatchUpSuccess(
        token: ChatListConnectionEvidenceToken,
        result: AccountCatchUpResult,
        startedWithConnectedRelays: Boolean,
    ) {
        diagnostics?.event(PerformancePhase.CONNECTION_CATCH_UP_SUCCEEDED, state)
        when {
            !hasConnectedRelays() -> observingConnectedCatchUp = false
            !startedWithConnectedRelays -> {
                readinessJob = null
                observe(launchCatchUpRequest())
            }
            else -> {
                observingConnectedCatchUp = false
                connectedRetryAttempt = 0
                state = state.applyCatchUpResult(token, result)
                if (state.phase == ChatListConnectionPhase.Ready) {
                    diagnostics?.event(PerformancePhase.CONNECTION_READY, state)
                }
            }
        }
    }

    /** Applies a failed catch-up outcome, keeping recovery open and retrying while relays stay up. */
    private suspend fun applyCatchUpFailure(
        token: ChatListConnectionEvidenceToken,
        result: AccountCatchUpResult,
    ) {
        observingConnectedCatchUp = false
        diagnostics?.event(PerformancePhase.CONNECTION_CATCH_UP_FAILED, state)
        when {
            !hasConnectedRelays() -> Unit
            canRetryConnectedCatchUp() -> retryConnectedCatchUp(token)
            else -> state = state.applyCatchUpResult(token, result)
        }
    }

    /** True when the current attempt is eligible for a bounded connected catch-up retry. */
    private fun canRetryConnectedCatchUp(): Boolean =
        state.phase == ChatListConnectionPhase.Attempting &&
            hasConnectedRelays() &&
            hasValidatedInternet() &&
            connectedRetryDelaysMs.isNotEmpty()

    /** Waits for the next bounded retry backoff and relaunches catch-up if the attempt is still live. */
    private suspend fun retryConnectedCatchUp(token: ChatListConnectionEvidenceToken) {
        val delayIndex = connectedRetryAttempt.coerceAtMost(connectedRetryDelaysMs.lastIndex)
        connectedRetryAttempt += 1
        state = state.copy(catchUpBackoffPending = true)
        delay(connectedRetryDelaysMs[delayIndex])
        val stillConnected = hasConnectedRelays() && hasValidatedInternet()
        if (!cleared && state.matches(token) && stillConnected) {
            readinessJob = null
            observe(launchCatchUpRequest())
        }
    }

    /** A failed native request settles readiness; cancellation still unwinds the owning observer. */
    private suspend fun awaitReadinessCatchUp(
        catchUp: Deferred<AccountCatchUpResult>,
        token: ChatListConnectionEvidenceToken,
    ): AccountCatchUpResult =
        runCatchingCancellable {
            awaitCatchUpAfterSupersession(
                initial = catchUp.await(),
                launchReplacement = {
                    if (!state.matches(token) || !state.phase.canAcceptReadiness) {
                        AccountCatchUpResult(AccountCatchUpOutcome.Failed)
                    } else {
                        diagnostics?.event(PerformancePhase.CONNECTION_CATCH_UP_SUPERSEDED, state)
                        launchCatchUpRequest().await()
                    }
                },
            )
        }.getOrElse { AccountCatchUpResult(AccountCatchUpOutcome.Failed) }

    /**
     * Moves an active session back into a fresh [ChatListConnectionPhase.Attempting] state on a
     * relay-only outage — cancelling any in-flight connected catch-up or retry backoff — so
     * reconnect immediately renders Catching up… and launches a post-outage connected catch-up.
     */
    fun onRelaysDisconnected() {
        if (cleared) return
        val shouldReset =
            when (state.phase) {
                ChatListConnectionPhase.Ready,
                ChatListConnectionPhase.Validating,
                -> true
                ChatListConnectionPhase.Attempting -> observingConnectedCatchUp || state.catchUpBackoffPending
                ChatListConnectionPhase.Idle -> false
            }
        if (shouldReset) {
            readinessJob?.cancel()
            observingConnectedCatchUp = false
            connectedRetryAttempt = 0
            state = state.beginReadinessRefresh(presentAttempt = true)
        }
    }

    /**
     * Starts a fresh connected catch-up whenever relays are confirmed connected while no connected
     * catch-up is in flight and the session is not already [ChatListConnectionPhase.Ready].
     * Silent [ChatListConnectionPhase.Validating] refreshes stay silent unless recovery is pending.
     */
    fun onRelaysConnected() {
        if (cleared || !hasValidatedInternet() || !hasCurrentSubscriptions()) return
        val needsConnectedCatchUp = state.phase != ChatListConnectionPhase.Ready && !observingConnectedCatchUp
        if (!needsConnectedCatchUp) return
        connectedRetryAttempt = 0
        val presentAttempt = state.phase != ChatListConnectionPhase.Validating || pendingRecovery != null
        state = state.beginReadinessRefresh(presentAttempt = presentAttempt)
        diagnostics?.begin(PerformancePhase.CONNECTION_RELAY_SAMPLE, state)
        observe(launchCatchUp())
    }

    /** Attributes only boundaries belonging to the current account/runtime/subscription attempt. */
    fun noteSubscriptionBoundary(
        attempt: ChatListConnectionState,
        phase: PerformancePhase,
        durationMs: Long = 0L,
    ) {
        if (state.sessionIdentityOrNull() == attempt.sessionIdentityOrNull()) {
            diagnostics?.event(phase, state, durationMs)
        }
    }

    /** Records a rendered status boundary without granting readiness or changing transport policy. */
    fun notePresentation(
        phase: PerformancePhase,
        durationMs: Long = 0L,
    ) {
        diagnostics?.event(phase, state, durationMs)
    }

    /** Completes the captured attempt without allowing stale work to replace newer state. */
    fun finishSessionAttempt(attempt: ChatListConnectionState) {
        val account = attempt.accountRef ?: return
        val finished =
            state.finishSessionAttempt(
                accountRef = account,
                runtimeGeneration = attempt.runtimeGeneration,
                bindEpoch = attempt.bindEpoch,
                sessionAttemptId = attempt.sessionAttemptId,
            )
        if (finished != state) {
            readinessJob?.cancel()
            observingConnectedCatchUp = false
            connectedRetryAttempt = 0
            state = finished
            diagnostics?.event(PerformancePhase.CONNECTION_SESSION_ENDED, state)
        }
    }

    /** Re-evaluates readiness after connectivity, lifecycle, or subscription evidence changes. */
    fun refresh(
        presentAttempt: Boolean,
        source: PerformancePhase = PerformancePhase.CONNECTION_SESSION_VALIDATION,
    ) {
        if (!cleared) {
            when {
                !hasValidatedInternet() -> {
                    invalidate(PerformancePhase.CONNECTION_NETWORK_LOST)
                }
                hasCurrentSubscriptions() && shouldRefresh(presentAttempt) -> {
                    state = state.beginReadinessRefresh(presentAttempt)
                    diagnostics?.begin(
                        if (presentAttempt) PerformancePhase.CONNECTION_NETWORK_RECOVERY else source,
                        state,
                    )
                    observe(launchCatchUp())
                }
                else -> diagnostics?.event(source, state)
            }
        }
    }

    private fun shouldRefresh(presentAttempt: Boolean): Boolean =
        when (state.phase) {
            ChatListConnectionPhase.Attempting -> false
            ChatListConnectionPhase.Validating -> presentAttempt
            ChatListConnectionPhase.Idle,
            ChatListConnectionPhase.Ready,
            -> true
        }

    /** Starts or joins the process-owned catch-up for the current account and network lifetime. */
    fun launchCatchUp(): Deferred<AccountCatchUpResult> = launchCatchUpRequest()

    /** Invalidates current readiness and cancels any result awaiting publication. */
    fun invalidate(source: PerformancePhase = PerformancePhase.CONNECTION_INVALIDATED) {
        readinessJob?.cancel()
        observingConnectedCatchUp = false
        connectedRetryAttempt = 0
        if (source != PerformancePhase.CONNECTION_INVALIDATED) diagnostics?.begin(source, state)
        if (state.phase != ChatListConnectionPhase.Idle) state = state.invalidateReadiness()
        diagnostics?.event(PerformancePhase.CONNECTION_INVALIDATED, state)
    }

    /** Permanently releases this owner and its pending readiness observation. */
    fun clear() {
        cleared = true
        readinessJob?.cancel()
        observingConnectedCatchUp = false
        connectedRetryAttempt = 0
        scope.cancel()
        diagnostics?.clear()
        pendingRecovery = null
        state = ChatListConnectionState()
    }
}

/**
 * Limits automatic full account catch-up to the initial local projection of one chat-list bind.
 *
 * Local subscription streams can end and reopen without indicating that the network session has
 * changed. Those stream retries must not amplify into repeated full account synchronization.
 */
internal class ChatListCatchUpGate {
    private var claimed = false

    /** Claims the bind's single automatic full account catch-up. */
    fun claimInitial(): Boolean = (!claimed).also { if (it) claimed = true }
}
