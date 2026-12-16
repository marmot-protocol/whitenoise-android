package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
            if (available == true) cancellationFlow(key).value = AttachmentCancellationState.None
            availabilitySignals.onRefresh(key, available)
        }
    }

    /**
     * Marks the transfer running for [key], if any, as one a deliberate tap joined, so its load can still register its
     * download as the user's own when it reaches acquisition. Returns whether a transfer was running.
     */
    fun markTapped(key: String): Boolean {
        val running =
            synchronized(lock) { active[key]?.takeUnless { it.isCompleted }?.also { tapped += it } } ?: return false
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
    @Suppress("TooGenericExceptionCaught") // The owner must settle a terminal state for any non-cancellation exception.
    fun request(
        key: String,
        load: suspend () -> ByteArray,
        availableAfterLoad: suspend () -> Boolean,
    ): Deferred<ByteArray> {
        var created = false
        val deferred =
            synchronized(lock) {
                active[key]?.takeUnless { it.isCompleted }?.let { return@synchronized it }
                val state = stateFlow(key)
                val stateBeforeDownload = state.value
                cancellations.remove(key)
                cancellationFlow(key).value = AttachmentCancellationState.None
                val lifetime = terminalLifetime(key)
                val token = lifetime.advance()
                if (stateBeforeDownload != AttachmentTransferState.Available) {
                    state.value = AttachmentTransferState.Downloading
                }
                scope
                    .async(start = CoroutineStart.LAZY) {
                        try {
                            val bytes = load()
                            // MDK rejects empty plaintext when creating media;
                            // receiving an empty result violates that contract.
                            check(bytes.isNotEmpty()) { "attachment download returned empty plaintext" }
                            val retained = probeAvailability(availableAfterLoad)
                            publishOwnedTerminalState(
                                key,
                                state,
                                lifetime,
                                token,
                                attachmentStateAfterRetention(retained),
                            )
                            bytes
                        } catch (cancellation: CancellationException) {
                            publishOwnedTerminalState(
                                key,
                                state,
                                lifetime,
                                token,
                                cancellationTerminalState(stateBeforeDownload),
                            )
                            throw cancellation
                        } catch (exception: Exception) {
                            val terminal = loadFailureState(exception, availableAfterLoad)
                            publishOwnedTerminalState(key, state, lifetime, token, terminal)
                            throw exception
                        }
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
                        retireStateIfUnused(key)
                    }
                }
            }
            deferred.start()
        }
        return deferred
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

    /** A cancelled or superseded host owner cannot publish a late terminal result. */
    private fun publishOwnedTerminalState(
        key: String,
        state: MutableStateFlow<AttachmentTransferState>,
        lifetime: StalenessGuard,
        token: Long,
        value: AttachmentTransferState,
    ) {
        synchronized(lock) {
            if (terminalLifetimes[key] === lifetime && states[key] === state) {
                lifetime.runIfCurrent(token) { publishTerminalState(key, state, value) }
            }
        }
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
    ) {
        synchronized(lock) {
            state.value = value
            terminalLifetime(key).advance()
            availabilitySignals.onTerminal(key, value)
        }
    }

    /**
     * The state a failed load leaves. A body acquired but too large for a byte-returning read did not fail to
     * transfer and a retry cannot shrink it, so it settles on whether it is retained, while byte consumers still get
     * the exception and take a file-backed path. Every other failure is a failure.
     */
    private suspend fun loadFailureState(
        exception: Exception,
        availableAfterLoad: suspend () -> Boolean,
    ): AttachmentTransferState =
        if (exception is AttachmentTooLargeToPresentException) {
            attachmentStateAfterRetention(probeAvailability(availableAfterLoad))
        } else {
            exception.failedTransferState()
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

internal class AttachmentAvailabilitySignals {
    private val waiters = mutableMapOf<String, MutableSet<CompletableDeferred<Unit>>>()
    private val lastCacheAvailability = mutableMapOf<String, Boolean>()

    fun register(key: String): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { waiter ->
            waiters.getOrPut(key, ::mutableSetOf).add(waiter)
        }

    fun unregister(
        key: String,
        waiter: CompletableDeferred<Unit>,
    ) {
        waiters[key]?.let { registered ->
            registered.remove(waiter)
            if (registered.isEmpty()) {
                waiters.remove(key)
            }
        }
    }

    fun hasWaiters(key: String): Boolean = waiters[key].isNullOrEmpty().not()

    fun onRefresh(
        key: String,
        available: Boolean?,
    ) {
        val previous = lastCacheAvailability[key]
        if (available != null) {
            lastCacheAvailability[key] = available
        }
        if (available == true && previous != true) {
            completeWaiters(key)
        }
    }

    fun onTerminal(
        key: String,
        state: AttachmentTransferState,
    ) {
        when (state) {
            AttachmentTransferState.Available -> {
                lastCacheAvailability[key] = true
                completeWaiters(key)
            }
            AttachmentTransferState.NotRetained -> lastCacheAvailability[key] = false
            else -> Unit
        }
    }

    fun retire(key: String) {
        waiters.remove(key)?.forEach { it.cancel() }
        lastCacheAvailability.remove(key)
    }

    private fun completeWaiters(key: String) {
        waiters.remove(key)?.forEach { it.complete(Unit) }
    }
}

private suspend fun probeForRefresh(probe: suspend () -> Boolean): Boolean? =
    try {
        probe()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }

private fun cancellationTerminalState(stateBeforeDownload: AttachmentTransferState): AttachmentTransferState =
    when {
        stateBeforeDownload == AttachmentTransferState.Available -> AttachmentTransferState.Available
        else -> AttachmentTransferState.Remote
    }

/** The state after an availability probe: a verified body wins, and a settled outcome stays until the user acts. */
private fun refreshedState(
    previous: AttachmentTransferState,
    available: Boolean?,
): AttachmentTransferState =
    when {
        // A verified cache publication that won the cancel race is still the
        // truthful answer, and marmot-protocol/whitenoise-android#2045 allows it.
        available == true -> AttachmentTransferState.Available
        available == null && previous == AttachmentTransferState.Resolving -> AttachmentTransferState.Remote
        available == null -> previous
        // Loss of a previously displayed body is not a new automatic-download demand.
        previous == AttachmentTransferState.Available -> AttachmentTransferState.NotRetained
        previous == AttachmentTransferState.NotRetained -> AttachmentTransferState.NotRetained
        previous == AttachmentTransferState.Failed -> AttachmentTransferState.Failed
        previous == AttachmentTransferState.StorageBlocked -> AttachmentTransferState.StorageBlocked
        previous == AttachmentTransferState.Cancelled -> AttachmentTransferState.Cancelled
        else -> AttachmentTransferState.Remote
    }

/**
 * A transfer MDK parked for lack of free space presents as such, even when a publication step wrapped the native
 * refusal; a policy block or automatic untrusted-sender deferral stays calm ([AttachmentTransferState.Remote]);
 * every other failure is an ordinary failure.
 */
internal fun Throwable.failedTransferState(): AttachmentTransferState =
    when {
        isAutomaticPolicyDeferral() -> AttachmentTransferState.Remote
        nativeTerminalState() == AttachmentTransferStateFfi.STORAGE_BLOCKED -> AttachmentTransferState.StorageBlocked
        nativeTerminalState() == AttachmentTransferStateFfi.POLICY_BLOCKED -> AttachmentTransferState.Remote
        else -> AttachmentTransferState.Failed
    }

/** True when [this] or a wrapped cause is a host automatic-download policy or permission deferral. */
internal fun Throwable.isAutomaticPolicyDeferral(): Boolean =
    generateSequence(this) { it.cause }.any { cause ->
        cause is AttachmentAutomaticPolicyDeferredException || cause is AttachmentPermissionPendingException
    }

/** True when [this] or a wrapped cause is a native demand that MDK left unadmitted (`NOT_REQUESTED`). */
internal fun Throwable.isNativeNotAdmitted(): Boolean =
    generateSequence(this) { it.cause }.any { cause ->
        cause is NativeAttachmentNotAdmittedException
    }

/** True when [this] or a wrapped cause is a host automatic-download deferral for sender trust policy. */
internal fun Throwable.isAutomaticUntrustedSenderDeferral(): Boolean =
    generateSequence(this) { it.cause }.any { cause ->
        val hold = (cause as? AttachmentAutomaticPolicyDeferredException)?.hold
        hold == AutomaticAttachmentHold.UntrustedSender || hold == AutomaticAttachmentHold.TrustPolicyUnavailable
    }

/** The state a terminal native acquisition ended in, found even when another step wrapped the refusal. */
internal fun Throwable.nativeTerminalState(): AttachmentTransferStateFfi? =
    generateSequence(this) { it.cause }.firstNotNullOfOrNull { (it as? NativeAttachmentTerminalException)?.state }

/** A failure log suffix naming MDK's terminal state, a fixed enum name that carries no attachment identity. */
internal fun Throwable.terminalStateLogSuffix(): String = nativeTerminalState()?.let { " state=$it" }.orEmpty()

private fun attachmentStateAfterRetention(retained: Boolean): AttachmentTransferState =
    if (retained) AttachmentTransferState.Available else AttachmentTransferState.NotRetained
