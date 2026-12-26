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

/**
 * Whether this transfer may still be joined. A cancelled owner that is still unwinding may not; one registered but not
 * yet started may, which `isActive` would deny and let a concurrent caller start a second transfer.
 */
private fun Deferred<*>.isJoinable(): Boolean = !isCancelled && !isCompleted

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

    // Cancel acknowledgements stale only a cache miss; a verified body still outranks them.
    private val acknowledgementLifetimes = mutableMapOf<String, StalenessGuard>()
    private val observerCounts = mutableMapOf<String, Int>()
    private val cancellations = mutableMapOf<String, Any>()
    private val cancellationStates = mutableMapOf<String, MutableStateFlow<AttachmentCancellationState>>()
    private val policyBlocks = AttachmentPolicyBlockStore()

    private data class RefreshClaim(
        val terminalLifetime: StalenessGuard,
        val terminalToken: Long,
        val refreshLifetime: StalenessGuard,
        val refreshToken: Long,
        val acknowledgementLifetime: StalenessGuard,
        val acknowledgementToken: Long,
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

    /** Clears any superseded pending or unconfirmed Cancel claim once a native Retry is accepted. */
    fun clearPendingCancellation(key: String) {
        synchronized(lock) {
            cancellations.remove(key)
            cancellationStates[key]?.value = AttachmentCancellationState.None
            retireStateIfUnused(key)
        }
    }

    /**
     * Publishes an immediate explicit retry-admission failure when no transfer for [key] can be joined. A pending
     * Cancel is dropped because the retry superseded it, while an already unconfirmed Cancel stays visible so stale
     * native progress does not override the explicit failure. A verified local copy (or an in-flight cache hit)
     * still wins over the refusal.
     */
    fun recordExplicitRetryFailure(
        key: String,
        failureState: AttachmentTransferState,
    ) {
        synchronized(lock) {
            if (active[key]?.isJoinable() == true) return
            states[key]?.takeUnless { it.value == AttachmentTransferState.Available }?.let { state ->
                if (cancellationFlow(key).value != AttachmentCancellationState.Unconfirmed) {
                    cancellations.remove(key)
                    cancellationFlow(key).value = AttachmentCancellationState.None
                }
                publishCancelOrRetryState(key, state, failureState)
                retireStateIfUnused(key)
            }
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
                val acknowledgementLifetime = ackLifetime(key)
                RefreshClaim(
                    terminalLifetime = terminalLifetime,
                    terminalToken = terminalLifetime.capture(),
                    refreshLifetime = refreshLifetime,
                    refreshToken = refreshLifetime.advance(),
                    acknowledgementLifetime = acknowledgementLifetime,
                    acknowledgementToken = acknowledgementLifetime.capture(),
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
            val state = currentStateForRefresh(key, claim, available == true) ?: return
            // Only a verified body outranks a Cancel that native has not acknowledged yet.
            if (available == true || !isCancellationPending(key)) {
                state.value = refreshedState(state.value, available)
            }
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
                active[key]?.takeIf { it.isJoinable() }?.also {
                    tapped += it
                    policyBlocks.setInteractiveActive(key, true)
                }
            } ?: return false
        running.invokeOnCompletion { synchronized(lock) { tapped -= running } }
        return true
    }

    /** Whether a deliberate tap joined the transfer running for [key]. */
    fun isTapped(key: String): Boolean =
        synchronized(lock) {
            active[key]?.takeIf { it.isJoinable() }?.let { it in tapped } == true
        }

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
                active[key]?.takeIf { it.isJoinable() }?.let { return@synchronized it }
                val state = stateFlow(key)
                val stateBeforeDownload = state.value
                resetPendingRequestMetadata(key, interactive = !automatic)
                val lifetime = terminalLifetime(key)
                val token = lifetime.advance()
                if (stateBeforeDownload != AttachmentTransferState.Available) {
                    state.value = AttachmentTransferState.Downloading
                }
                lateinit var owner: Deferred<ByteArray>
                owner =
                    scope.async(start = CoroutineStart.LAZY) {
                        runTransfer(
                            key,
                            state,
                            stateBeforeDownload,
                            owner,
                            lifetime,
                            token,
                            load,
                            availableAfterLoad,
                            automatic,
                            referenceKey,
                        )
                    }
                active[key] = owner
                created = true
                owner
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
        owner: Deferred<ByteArray>,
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
            publishOwnedTerminalState(key, state, owner, lifetime, token, attachmentStateAfterRetention(retained))
            bytes
        } catch (cancellation: CancellationException) {
            val terminal = cancellationTerminalState(stateBeforeDownload)
            publishOwnedTerminalState(key, state, owner, lifetime, token, terminal)
            throw cancellation
        } catch (exception: Exception) {
            val allowAutoDeferral = automatic && !isTapped(key)
            publishLoadFailure(
                key,
                state,
                owner,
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
     * Stops host delivery immediately and gives up the owner's slot, so a retry never joins it while it unwinds. Only
     * the returned native acknowledgement publishes Cancelled. An unconfirmed result publishes Failed and may still be
     * followed by a confirmation, while a newer retry or verified local availability wins.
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
                ackLifetime(key).advance()
                policyBlocks.setInteractiveActive(key, false)
                active.remove(key)?.also { tapped -= it }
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
                        publishCancelOrRetryState(
                            key,
                            state,
                            if (confirmed) AttachmentTransferState.Cancelled else AttachmentTransferState.Failed,
                        )
                    }
                    if (confirmed) cancellations.remove(key)
                }
                retireStateIfUnused(key)
            }
        }
    }

    /** Classifies a non-cancellation load failure and publishes both terminal state and any policy-block reason. */
    @Suppress("LongParameterList") // Matches publishOwnedTerminalState plus the failed exception, probe, and ref key.
    private suspend fun publishLoadFailure(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        owner: Deferred<ByteArray>,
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
        publishOwnedTerminalState(key, state, owner, lifetime, token, terminal, reason, referenceKey, tappedTerminal)
    }

    /**
     * A cancelled or superseded host owner cannot publish a late terminal result. When a deliberate tap has joined
     * the transfer by the time it publishes, [tappedValue] replaces an automatic policy block, which is dropped.
     */
    @Suppress("LongParameterList") // Carries the slot, staleness guard, terminal state, and optional policy reason.
    private fun publishOwnedTerminalState(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        owner: Deferred<ByteArray>,
        lifetime: StalenessGuard,
        token: Long,
        value: AttachmentTransferState,
        policyBlockReason: PolicyBlockReasonFfi? = null,
        referenceKey: String = "",
        tappedValue: AttachmentTransferState? = null,
    ) {
        synchronized(lock) {
            if (active[key] === owner && terminalLifetimes[key] === lifetime && states[key] === state) {
                // active[key] === owner fences cancelled or replaced owners before their coroutine finishes unwinding.
                val tapJoined = tappedValue != null && owner in tapped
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

    /**
     * Clears cancel and policy-block metadata once local availability is confirmed, and fences a cancelled owner still
     * unwinding so its late result cannot overwrite that availability.
     */
    private fun clearMetadataOnAvailable(key: String) {
        if (active[key]?.isCancelled == true) terminalLifetime(key).advance()
        cancellations.remove(key)
        cancellationFlow(key).value = AttachmentCancellationState.None
        policyBlocks.clear(key)
    }

    /** Allocates acknowledgement state only for the lifetime of the visible attachment. */
    private fun cancellationFlow(key: String): MutableStateFlow<AttachmentCancellationState> =
        cancellationStates.getOrPut(key) { MutableStateFlow(AttachmentCancellationState.None) }

    /**
     * Returns mutable state only when nothing newer superseded the probe. A Cancel acknowledgement supersedes a miss,
     * never a [verified] body.
     */
    private fun currentStateForRefresh(
        key: String,
        claim: RefreshClaim,
        verified: Boolean,
    ): MutableStateFlow<AttachmentTransferState>? {
        val superseded =
            terminalLifetimes[key] !== claim.terminalLifetime ||
                !claim.terminalLifetime.isCurrent(claim.terminalToken)
        val staleMiss = !verified && !claim.acknowledgementLifetime.isCurrent(claim.acknowledgementToken)
        return states[key]?.takeUnless { active[key]?.isJoinable() == true || superseded || staleMiss }
    }

    /** Publishes a Cancel or retry-refusal state without advancing the terminal fence, so verified cache hits land. */
    private fun publishCancelOrRetryState(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        value: AttachmentTransferState,
    ) {
        state.value = value
        policyBlocks.updateForTerminalState(key, value, null, "")
        ackLifetime(key).advance()
        availabilitySignals.onTerminal(key, value)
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

    /** Whether a Cancel of [key] is still waiting for its first native answer. */
    private fun isCancellationPending(key: String): Boolean {
        val acknowledgement = cancellationStates[key]?.value
        return key in cancellations && acknowledgement == AttachmentCancellationState.Pending
    }

    /** Removes per-key state and its guards once no joinable owner, observer, waiter or pending Cancel needs them. */
    private fun retireStateIfUnused(key: String) {
        val idle = active[key]?.isJoinable() != true && !availabilitySignals.hasWaiters(key)
        if (observerCounts[key] == 0 && idle && !isCancellationPending(key)) {
            observerCounts.remove(key)
            terminalLifetimes.remove(key)
            refreshLifetimes.remove(key)
            acknowledgementLifetimes.remove(key)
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

    /** Returns the per-attachment count of published Cancel acknowledgements. */
    private fun ackLifetime(key: String): StalenessGuard = acknowledgementLifetimes.getOrPut(key, ::StalenessGuard)
}
