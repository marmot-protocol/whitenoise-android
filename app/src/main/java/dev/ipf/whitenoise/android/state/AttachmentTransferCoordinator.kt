package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Presentation state for one received attachment transfer.
 *
 * This is short-lived controller state, not a second protocol-data store. MDK
 * remains authoritative for the attachment reference and the encrypted media
 * cache remains authoritative for local byte availability.
 */
internal enum class AttachmentTransferState {
    Resolving,
    Remote,
    Downloading,
    Available,
    NotRetained,
    Failed,

    /** The device lacks free space for this body; MDK keeps its checkpoint and readmits it once space frees. */
    StorageBlocked,
    Cancelled,
}

/** Native cancellation remains pending until acknowledged; an unconfirmed result never claims success. */
internal enum class AttachmentCancellationState { None, Pending, Unconfirmed }

/** True while a transfer is queued or running and can still be cancelled. */
internal fun AttachmentTransferState.isTransferInProgress(): Boolean =
    when (this) {
        AttachmentTransferState.Resolving,
        AttachmentTransferState.Downloading,
        -> true
        AttachmentTransferState.Remote,
        AttachmentTransferState.Available,
        AttachmentTransferState.NotRetained,
        AttachmentTransferState.Failed,
        AttachmentTransferState.StorageBlocked,
        AttachmentTransferState.Cancelled,
        -> false
    }

/** Detaches the host waiter for a user cancellation; native acknowledgement owns the Cancelled state. */
internal class AttachmentTransferCancelledByUserException : CancellationException(CANCELLED_BY_USER)

private const val CANCELLED_BY_USER = "attachment transfer cancelled by user"

/**
 * Carried by a load that a deliberate tap may join while it still probes the caches. [joined] reports such a tap and is
 * read as the load reaches acquisition, so the download is acquired as the tap's own (#4901).
 */
internal class AttachmentTapSignal(
    val joined: () -> Boolean,
) : AbstractCoroutineContextElement(AttachmentTapSignal) {
    /** The context key of [AttachmentTapSignal]. */
    companion object Key : CoroutineContext.Key<AttachmentTapSignal>
}

/**
 * Owns the UI-facing lifecycle of attachment downloads for one conversation.
 *
 * Callers may request the same attachment from auto-download and tap-to-open
 * paths, but only one coordinator-owned [Deferred] performs the work and owns
 * state transitions. Awaiting callers can disappear without cancelling that
 * owner; the underlying app-level download can still finish and publish to the
 * encrypted cache.
 */
@Suppress("TooManyFunctions") // Cohesive single-flight owner for one attachment transfer lifecycle.
internal class AttachmentTransferCoordinator(
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private val states = mutableMapOf<String, MutableStateFlow<AttachmentTransferState>>()
    private val availabilitySignals = AttachmentAvailabilitySignals()
    private val active = mutableMapOf<String, Deferred<ByteArray>>()

    // Running transfers a deliberate tap joined, by identity, until each completes (#4901).
    private val tapped = mutableSetOf<Deferred<ByteArray>>()

    private val terminalLifetimes = mutableMapOf<String, StalenessGuard>()
    private val refreshLifetimes = mutableMapOf<String, StalenessGuard>()
    private val observerCounts = mutableMapOf<String, Int>()
    private val cancellations = mutableMapOf<String, Any>()
    private val cancellationStates = mutableMapOf<String, MutableStateFlow<AttachmentCancellationState>>()
    private val policyBlocks = AttachmentPolicyBlockStore()

    private data class RefreshClaim(
        val terminalLifetime: StalenessGuard,
        val terminalToken: Long,
        val refreshLifetime: StalenessGuard,
        val refreshToken: Long,
    )

    fun acquireState(
        key: String,
        initiallyAvailable: Boolean,
    ): StateFlow<AttachmentTransferState> =
        synchronized(lock) {
            observerCounts[key] = (observerCounts[key] ?: 0) + 1
            stateFlow(key, initiallyAvailable).asStateFlow()
        }

    fun releaseState(key: String) {
        synchronized(lock) {
            observerCounts[key]?.let { observers ->
                observerCounts[key] = (observers - 1).coerceAtLeast(0)
                retireStateIfUnused(key)
            }
        }
    }

    fun state(
        key: String,
        initiallyAvailable: Boolean,
    ): StateFlow<AttachmentTransferState> =
        synchronized(lock) {
            stateFlow(key, initiallyAvailable).asStateFlow()
        }

    /** Returns presentation-only cancellation acknowledgement for an observed attachment. */
    fun cancellationState(key: String): StateFlow<AttachmentCancellationState> =
        synchronized(lock) {
            cancellationFlow(key).asStateFlow()
        }

    /** Returns any retained reference-scoped automatic policy block for an observed attachment slot. */
    fun retainedPolicyBlock(key: String): StateFlow<RetainedPolicyBlock?> =
        synchronized(lock) {
            policyBlocks.flow(key)
        }

    /** Returns whether a user-initiated interactive transfer is currently running for [key]. */
    fun interactiveActive(key: String): StateFlow<Boolean> = synchronized(lock) { policyBlocks.interactiveFlow(key) }

    /** Monotonic revision bumped when Retry or Cancel supersedes idle native outcome probes. */
    val outcomeReadRevision: StateFlow<Long> get() = policyBlocks.outcomeReadRevision

    /** Marks any in-flight idle native outcome read for [key] superseded after Retry or Cancel. */
    fun supersedeNativeOutcomeRead(key: String) {
        synchronized(lock) { policyBlocks.supersedeOutcomeRead(key) }
    }

    /** Returns the cached idle native outcome entry for [key], if any. */
    fun cachedOutcomeRead(key: String): NativeOutcomeRead? = synchronized(lock) { policyBlocks.cachedOutcomeRead(key) }

    /** Stores [read] for [key] only if no newer Retry/Cancel/admission superseded [expectedHeld] while reading. */
    fun storeNativeOutcomeReadIfCurrent(
        key: String,
        expectedHeld: NativeOutcomeRead?,
        read: NativeOutcomeRead,
    ): Boolean = synchronized(lock) { policyBlocks.storeOutcomeReadIfCurrent(key, expectedHeld, read) }

    /** Publishes an immediate explicit retry-admission failure when no transfer job is active for [key]. */
    fun recordExplicitRetryFailure(
        key: String,
        failureState: AttachmentTransferState,
    ) {
        synchronized(lock) {
            if (active[key]?.isCompleted == false) return
            states[key]?.let { publishTerminalState(key, it, failureState) }
        }
    }

    /** Waits for a fresh retained/cache-confirmed completion for exactly one attachment key. */
    suspend fun awaitNextAvailability(key: String) {
        val waiter = synchronized(lock) { availabilitySignals.register(key) }
        try {
            waiter.await()
        } finally {
            synchronized(lock) {
                availabilitySignals.unregister(key, waiter)
                retireStateIfUnused(key)
            }
        }
    }

    /** Refreshes availability without disturbing a download already in flight. */
    suspend fun refresh(
        key: String,
        probe: suspend () -> Boolean,
    ) {
        val claim =
            synchronized(lock) {
                val terminalLifetime = terminalLifetime(key)
                val refreshLifetime = refreshLifetime(key)
                RefreshClaim(
                    terminalLifetime = terminalLifetime,
                    terminalToken = terminalLifetime.capture(),
                    refreshLifetime = refreshLifetime,
                    refreshToken = refreshLifetime.advance(),
                )
            }
        val available = probeForRefresh(probe)
        synchronized(lock) {
            // A newer cache probe supersedes this result. In particular, a
            // slow cold miss must not demote a later authenticated L2 hit and
            // transiently reopen the automatic-download path. Guard identity
            // also rejects a probe from a retired lifecycle after this key is
            // reopened and its numeric tokens begin again.
            if (
                refreshLifetimes[key] !== claim.refreshLifetime ||
                !claim.refreshLifetime.isCurrent(claim.refreshToken)
            ) {
                return
            }
            // The cache probe runs outside the lock. A transfer may finish and
            // publish a newer terminal state while the probe is suspended, so
            // never let that stale result overwrite the completion state.
            val state = currentStateForRefresh(key, claim.terminalLifetime, claim.terminalToken) ?: return
            state.value = refreshedState(state.value, available)
            if (available == true) clearMetadataOnAvailable(key)
            availabilitySignals.onRefresh(key, available)
        }
    }

    /**
     * Marks the transfer running for [key], if any, as one a deliberate tap joined, so its load can still register its
     * download as the user's own when it reaches acquisition. Returns whether a transfer was running.
     */
    fun markTapped(key: String): Boolean {
        val running =
            synchronized(lock) {
                policyBlocks.clear(key)
                active[key]?.takeUnless { it.isCompleted }?.also {
                    tapped += it
                    policyBlocks.setInteractiveActive(key, true)
                }
            } ?: return false
        running.invokeOnCompletion { synchronized(lock) { tapped -= running } }
        return true
    }

    /** Whether a deliberate tap joined the transfer running for [key]. */
    fun isTapped(key: String): Boolean = synchronized(lock) { active[key]?.let { it in tapped } == true }

    /**
     * Returns the existing transfer when present, otherwise starts one owner.
     * A cache-hot load keeps [AttachmentTransferState.Available] to avoid a
     * one-frame spinner while bytes are read for external opening. A body
     * acquired but too large for [load]'s byte array settles as retained or
     * not, never as Failed, while its awaiters still receive the exception.
     */
    fun request(
        key: String,
        load: suspend () -> ByteArray,
        availableAfterLoad: suspend () -> Boolean,
    ): Deferred<ByteArray> = request(key, false, "", load, availableAfterLoad)

    /** Starts or joins one transfer owner with explicit automatic-priority and authoritative reference-key tracking. */
    fun request(
        key: String,
        automatic: Boolean,
        referenceKey: String = "",
        load: suspend () -> ByteArray,
        availableAfterLoad: suspend () -> Boolean,
    ): Deferred<ByteArray> {
        var created = false
        val deferred =
            synchronized(lock) {
                active[key]?.takeUnless { it.isCompleted }?.let { return@synchronized it }
                val state = stateFlow(key)
                val stateBeforeDownload = state.value
                resetPendingRequestMetadata(key, interactive = !automatic)
                val lifetime = terminalLifetime(key)
                val token = lifetime.advance()
                if (stateBeforeDownload != AttachmentTransferState.Available) {
                    state.value = AttachmentTransferState.Downloading
                }
                scope
                    .async(start = CoroutineStart.LAZY) {
                        runTransfer(
                            key,
                            state,
                            stateBeforeDownload,
                            lifetime,
                            token,
                            load,
                            availableAfterLoad,
                            automatic,
                            referenceKey,
                        )
                    }.also {
                        active[key] = it
                        created = true
                    }
            }
        if (created) {
            deferred.invokeOnCompletion {
                synchronized(lock) {
                    if (active[key] === deferred) {
                        active.remove(key)
                        policyBlocks.setInteractiveActive(key, false)
                        retireStateIfUnused(key)
                    }
                }
            }
            deferred.start()
        }
        return deferred
    }

    /** Executes one coordinator-owned transfer load and publishes its terminal state or policy refusal. */
    @Suppress("TooGenericExceptionCaught", "LongParameterList", "SuspendFunSwallowedCancellation")
    private suspend fun runTransfer(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        stateBeforeDownload: AttachmentTransferState,
        lifetime: StalenessGuard,
        token: Long,
        load: suspend () -> ByteArray,
        availableAfterLoad: suspend () -> Boolean,
        automatic: Boolean,
        referenceKey: String,
    ): ByteArray =
        try {
            val bytes = load()
            // MDK rejects empty plaintext when creating media; receiving an empty result violates that contract.
            check(bytes.isNotEmpty()) { "attachment download returned empty plaintext" }
            val retained = probeAvailability(availableAfterLoad)
            publishOwnedTerminalState(key, state, lifetime, token, attachmentStateAfterRetention(retained))
            bytes
        } catch (cancellation: CancellationException) {
            publishOwnedTerminalState(key, state, lifetime, token, cancellationTerminalState(stateBeforeDownload))
            throw cancellation
        } catch (exception: Exception) {
            val allowAutoDeferral = automatic && !isTapped(key)
            publishLoadFailure(
                key,
                state,
                lifetime,
                token,
                exception,
                availableAfterLoad,
                allowAutoDeferral,
                referenceKey,
            )
            throw exception
        }

    /**
     * Stops host delivery immediately; only the returned native acknowledgement publishes Cancelled.
     * An unconfirmed result publishes Failed, while a newer retry or verified local availability wins.
     */
    fun cancel(
        key: String,
        nativeActive: Boolean = false,
    ): (Boolean) -> Unit {
        val claim = Any()
        val owner =
            synchronized(lock) {
                val state = states[key]
                val eligible =
                    state?.let {
                        val cancellable = nativeActive || it.value.isTransferInProgress()
                        it.value != AttachmentTransferState.Available && cancellable
                    } == true
                if (!eligible) return {}
                requireNotNull(state)
                state.value = AttachmentTransferState.Downloading
                cancellations[key] = claim
                cancellationFlow(key).value = AttachmentCancellationState.Pending
                policyBlocks.clear(key)
                terminalLifetime(key).advance()
                active[key]?.takeUnless { it.isCompleted }
            }
        owner?.cancel(AttachmentTransferCancelledByUserException())
        return { confirmed ->
            synchronized(lock) {
                if (cancellations[key] === claim) {
                    states[key]?.takeUnless { it.value == AttachmentTransferState.Available }?.let { state ->
                        cancellationFlow(key).value =
                            if (confirmed) {
                                AttachmentCancellationState.None
                            } else {
                                AttachmentCancellationState.Unconfirmed
                            }
                        publishTerminalState(
                            key,
                            state,
                            if (confirmed) AttachmentTransferState.Cancelled else AttachmentTransferState.Failed,
                        )
                    }
                }
            }
        }
    }

    /** Classifies a non-cancellation load failure and publishes both terminal state and any policy-block reason. */
    @Suppress("LongParameterList") // Matches publishOwnedTerminalState plus the failed exception, probe, and ref key.
    private suspend fun publishLoadFailure(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        lifetime: StalenessGuard,
        token: Long,
        exception: Exception,
        availableAfterLoad: suspend () -> Boolean,
        automatic: Boolean,
        referenceKey: String,
    ) {
        val terminal = loadFailureState(exception, availableAfterLoad, automatic)
        val reason =
            exception.nativePolicyBlockReason().takeIf {
                automatic && terminal == AttachmentTransferState.Remote
            }
        // A tap can join while the availability probe suspends, so it is read again when the result publishes.
        val tappedTerminal = reason?.let { exception.failedTransferState(automatic = false) }
        publishOwnedTerminalState(key, state, lifetime, token, terminal, reason, referenceKey, tappedTerminal)
    }

    /**
     * A cancelled or superseded host owner cannot publish a late terminal result. When a deliberate tap has joined
     * the transfer by the time it publishes, [tappedValue] replaces an automatic policy block, which is dropped.
     */
    @Suppress("LongParameterList") // Carries the slot, staleness guard, terminal state, and optional policy reason.
    private fun publishOwnedTerminalState(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        lifetime: StalenessGuard,
        token: Long,
        value: AttachmentTransferState,
        policyBlockReason: PolicyBlockReasonFfi? = null,
        referenceKey: String = "",
        tappedValue: AttachmentTransferState? = null,
    ) {
        synchronized(lock) {
            if (terminalLifetimes[key] === lifetime && states[key] === state) {
                val tapJoined = tappedValue != null && active[key]?.let { it in tapped } == true
                lifetime.runIfCurrent(token) {
                    if (tapJoined) {
                        publishTerminalState(key, state, checkNotNull(tappedValue), null, referenceKey)
                    } else {
                        publishTerminalState(key, state, value, policyBlockReason, referenceKey)
                    }
                }
            }
        }
    }

    /** Clears prior cancel and policy-block metadata when a fresh transfer request begins. */
    private fun resetPendingRequestMetadata(
        key: String,
        interactive: Boolean,
    ) {
        cancellations.remove(key)
        cancellationFlow(key).value = AttachmentCancellationState.None
        policyBlocks.clear(key)
        policyBlocks.supersedeOutcomeRead(key)
        policyBlocks.setInteractiveActive(key, interactive)
    }

    /** Clears cancel and policy-block metadata once local availability is confirmed. */
    private fun clearMetadataOnAvailable(key: String) {
        cancellationFlow(key).value = AttachmentCancellationState.None
        policyBlocks.clear(key)
    }

    /** Allocates acknowledgement state only for the lifetime of the visible attachment. */
    private fun cancellationFlow(key: String): MutableStateFlow<AttachmentCancellationState> =
        cancellationStates.getOrPut(key) { MutableStateFlow(AttachmentCancellationState.None) }

    /** Returns mutable state only when no newer terminal publication superseded the probe. */
    private fun currentStateForRefresh(
        key: String,
        terminalLifetime: StalenessGuard,
        terminalToken: Long,
    ): MutableStateFlow<AttachmentTransferState>? =
        states[key]?.takeUnless {
            active[key]?.isCompleted == false ||
                terminalLifetimes[key] !== terminalLifetime ||
                !terminalLifetime.isCurrent(terminalToken)
        }

    /** Publishes a terminal transfer result and invalidates every suspended cache probe. */
    private fun publishTerminalState(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        value: AttachmentTransferState,
        policyBlockReason: PolicyBlockReasonFfi? = null,
        referenceKey: String = "",
    ) {
        synchronized(lock) {
            state.value = value
            policyBlocks.updateForTerminalState(key, value, policyBlockReason, referenceKey)
            terminalLifetime(key).advance()
            availabilitySignals.onTerminal(key, value)
        }
    }

    /**
     * The state a failed load leaves. A body acquired but too large for a byte-returning read did not fail to
     * transfer and a retry cannot shrink it, so it settles on whether it is retained, while byte consumers still get
     * the exception and take a file-backed path. An automatic policy deferral also rechecks availability so a late
     * refusal never hides bytes another surface already materialized. Every other failure is a failure.
     */
    private suspend fun loadFailureState(
        exception: Exception,
        availableAfterLoad: suspend () -> Boolean,
        automatic: Boolean,
    ): AttachmentTransferState =
        if (exception is AttachmentTooLargeToPresentException) {
            attachmentStateAfterRetention(probeAvailability(availableAfterLoad))
        } else {
            val failedState = exception.failedTransferState(automatic)
            if (failedState == AttachmentTransferState.Remote && probeAvailability(availableAfterLoad)) {
                AttachmentTransferState.Available
            } else {
                failedState
            }
        }

    /** Converts a non-cancellation cache probe failure into an unavailable result. */
    private suspend fun probeAvailability(probe: suspend () -> Boolean): Boolean =
        try {
            probe()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            false
        }

    /** Removes per-key state and its guards after both owners and observers have departed. */
    private fun retireStateIfUnused(key: String) {
        if (
            observerCounts[key] == 0 &&
            active[key]?.isCompleted != false &&
            !availabilitySignals.hasWaiters(key)
        ) {
            observerCounts.remove(key)
            terminalLifetimes.remove(key)
            refreshLifetimes.remove(key)
            states.remove(key)
            cancellations.remove(key)
            cancellationStates.remove(key)
            policyBlocks.retire(key)
            availabilitySignals.retire(key)
        }
    }

    /** Returns the retained per-key state, seeding cache availability only on first access. */
    private fun stateFlow(
        key: String,
        initiallyAvailable: Boolean = false,
    ): MutableStateFlow<AttachmentTransferState> =
        states
            .getOrPut(key) {
                MutableStateFlow(
                    if (initiallyAvailable) {
                        AttachmentTransferState.Available
                    } else {
                        AttachmentTransferState.Resolving
                    },
                )
            }.also { state ->
                if (initiallyAvailable && state.value == AttachmentTransferState.Resolving) {
                    state.value = AttachmentTransferState.Available
                }
            }

    /** Returns the per-attachment fence for transfer terminal publications. */
    private fun terminalLifetime(key: String): StalenessGuard = terminalLifetimes.getOrPut(key, ::StalenessGuard)

    /** Returns the per-attachment fence for cache availability probes. */
    private fun refreshLifetime(key: String): StalenessGuard = refreshLifetimes.getOrPut(key, ::StalenessGuard)
}
