@file:Suppress("TooManyFunctions") // Single lifecycle owner for lease acquisition, dispatch bounds, and retirement.

package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.HandoffRegistrationRequest
import dev.ipf.whitenoise.android.media.RegisteredAttachmentHandoff
import dev.ipf.whitenoise.android.media.exportFileName
import dev.ipf.whitenoise.android.media.exportMime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val DEFAULT_RELEASE_RETRY_DELAYS_MS = listOf(50L, 150L, 450L)

/**
 * Coordinates MDK attachment handoff lease acquisition, opaque-token provider registration, bounded dispatched
 * retention, cancellation shielding, and account/message/erase retirement.
 */
internal class AttachmentHandoffCoordinator(
    private val authority: String,
    private val gateway: AttachmentHandoffGateway,
    revokeGrant: (Uri) -> Unit,
    private val allowedRoot: () -> File? = { null },
    private val registry: AttachmentHandoffRegistry = AttachmentHandoffRegistry.shared,
    private val newControl: () -> HandoffTransferControl = ::NativeHandoffTransferControl,
    private val maxDispatchedBytes: Long = DEFAULT_MAX_DISPATCHED_HANDOFF_BYTES,
    private val maxDispatchedLeases: Int = DEFAULT_MAX_DISPATCHED_HANDOFF_LEASES,
    releaseRetryDelaysMs: List<Long> = DEFAULT_RELEASE_RETRY_DELAYS_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val coordinatorScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) {
    private val stateLock = Any()
    private val globalGeneration = AtomicLong()
    private val dispatchSequence = AtomicLong()
    private val accountGenerations = ConcurrentHashMap<String, AtomicLong>()
    private val inFlightAcquisitions = LinkedHashSet<InFlightHandoffControl>()
    private val trackedHandles = LinkedHashMap<String, TrackedHandoff>()
    private val fences = AttachmentHandoffFences()
    private val settlement =
        AttachmentHandoffSettlement(
            stateLock = stateLock,
            gateway = gateway,
            revokeGrant = revokeGrant,
            releaseRetryDelaysMs = releaseRetryDelaysMs,
            ioDispatcher = ioDispatcher,
            coordinatorScope = coordinatorScope,
        )

    /** Acquires a message handoff lease under cancellation shielding; returns null when MDK has no local body. */
    suspend fun acquireMessageHandoff(request: MessageHandoffRequest): OwnedAttachmentHandoff? =
        acquireShielded(
            accountRef = request.accountRef,
            messageIdHex = request.target.displayMessageIdHex,
            sourceMessageIdHex = request.target.sourceMessageIdHex,
            ciphertextSha256 = request.ciphertextSha256,
            attachmentIndex = request.target.attachmentIndex,
            messageFenceGeneration = request.messageFenceGeneration,
            isStillWanted = request.isStillWanted,
        ) { control ->
            gateway.openMessageHandoff(request.accountRef, request.groupIdHex, request.target.toFfi(), control)
        }

    /** Acquires a draft handoff lease under cancellation shielding; returns null when the draft lacks it. */
    suspend fun acquireDraftHandoff(request: DraftHandoffRequest): OwnedAttachmentHandoff? =
        acquireShielded(
            accountRef = request.accountRef,
            messageIdHex = null,
            sourceMessageIdHex = null,
            ciphertextSha256 = null,
            attachmentIndex = -1,
            messageFenceGeneration = null,
            isStillWanted = request.isStillWanted,
        ) { control ->
            gateway.openDraftHandoff(request.accountRef, request.revision, request.attachmentId, control)
        }

    /** Marks a single handle or multi-share batch dispatched and evicts oldest prior leases over cap. */
    fun markDispatchedBatch(handles: Collection<OwnedAttachmentHandoff>) {
        if (handles.isEmpty()) return
        val batchTokens = handles.mapTo(HashSet()) { it.token }
        val releases =
            synchronized(stateLock) {
                for (handle in handles) {
                    val tracked = trackedHandles[handle.token] ?: continue
                    if (!tracked.dispatched) {
                        tracked.dispatched = true
                        tracked.dispatchSeq = dispatchSequence.incrementAndGet()
                    }
                }
                settlement.enqueueAsyncReleasesLocked(selectDispatchedEvictionsLocked(batchTokens))
            }
        releases.forEach { it.job?.start() }
    }

    /** Releases [handle] if and only if it has not been marked dispatched. */
    fun releaseUndispatched(handle: OwnedAttachmentHandoff) {
        releaseUndispatchedBatch(listOf(handle))
    }

    /** Releases every undispatched handle in [handles]; dispatched handles are never touched here. */
    fun releaseUndispatchedBatch(handles: Collection<OwnedAttachmentHandoff>) {
        if (handles.isEmpty()) return
        val releases =
            synchronized(stateLock) {
                val toRetire =
                    handles.mapNotNull { handle ->
                        val tracked = trackedHandles[handle.token]
                        if (tracked != null && !tracked.dispatched) {
                            trackedHandles.remove(handle.token)
                            registry.unregister(handle.token)
                            tracked.entry
                        } else {
                            null
                        }
                    }
                settlement.enqueueAsyncReleasesLocked(toRetire)
            }
        releases.forEach { it.job?.start() }
    }

    /** Increments [accountRef]'s generation and cancels in-flight native copies for that account. */
    fun fenceAccount(accountRef: String) {
        synchronized(stateLock) {
            fenceAccountLocked(accountRef)
        }
    }

    /** Synchronously revokes provider access for [accountRef] and launches tracked shielded native releases. */
    fun retireAccount(accountRef: String) {
        val releases =
            synchronized(stateLock) {
                fenceAccountLocked(accountRef)
                settlement.enqueueAsyncReleasesLocked(removeLocked { it.accountRef == accountRef })
            }
        releases.forEach { it.job?.start() }
    }

    /** Retires every tracked or in-flight account except [preserveRetainedAccountRef] (or all when null). */
    fun retireAccountsExcept(preserveRetainedAccountRef: String?) {
        val releases =
            synchronized(stateLock) {
                if (preserveRetainedAccountRef == null) globalGeneration.incrementAndGet()
                val targets = LinkedHashSet<String>()
                trackedHandles.values.forEach {
                    if (it.entry.accountRef != preserveRetainedAccountRef) targets += it.entry.accountRef
                }
                inFlightAcquisitions.forEach {
                    if (it.accountRef != preserveRetainedAccountRef) targets += it.accountRef
                }
                accountGenerations.keys.forEach {
                    if (it != preserveRetainedAccountRef) targets += it
                }
                targets.forEach(::fenceAccountLocked)
                settlement.enqueueAsyncReleasesLocked(removeLocked { it.accountRef != preserveRetainedAccountRef })
            }
        releases.forEach { it.job?.start() }
    }

    /** Retires [accountRef] and awaits all in-flight opens, releases, and retries in a shielded block. */
    suspend fun retireAccountAndAwait(
        accountRef: String,
        onFailure: (String, Throwable) -> Unit = { _, _ -> },
    ): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            val (opens, existingReleases, ownReleases) =
                synchronized(stateLock) {
                    fenceAccountLocked(accountRef)
                    val matchingOpens = inFlightAcquisitions.filter { it.accountRef == accountRef }
                    val activeReleases = settlement.snapshotInFlightReleasesLocked(accountRef)
                    val created = settlement.enqueueAsyncReleasesLocked(removeLocked { it.accountRef == accountRef })
                    Triple(matchingOpens, activeReleases, created)
                }
            settlement.finishAwaitedRetirement(
                opens = opens,
                existingReleases = existingReleases,
                ownReleases = ownReleases,
                snapshotLateLocked = {
                    val existing = settlement.snapshotInFlightReleasesLocked(accountRef)
                    val created = settlement.enqueueAsyncReleasesLocked(removeLocked { it.accountRef == accountRef })
                    existing to created
                },
                matchesPending = { it.accountRef == accountRef },
                onFailure = onFailure,
            )
        }

    /** Retires active leases and awaits matching in-flight opens, async releases, and pending retries. */
    suspend fun retireMessages(
        accountRef: String,
        messageIdsHex: Set<String>,
        ciphertextSha256: Set<String> = emptySet(),
        onFailure: (String, Throwable) -> Unit = { _, _ -> },
    ): Boolean {
        if (messageIdsHex.isEmpty() && ciphertextSha256.isEmpty()) return true
        val normalizedIds = messageIdsHex.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        val normalizedHashes = ciphertextSha256.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        val (opens, existingReleases, ownReleases) =
            synchronized(stateLock) {
                fences.recordRemoval(accountRef, normalizedIds, normalizedHashes)
                val matchingOpens =
                    inFlightAcquisitions.filter {
                        it.releaseIdentity().matchesMessage(accountRef, normalizedIds, normalizedHashes)
                    }
                matchingOpens.forEach(InFlightHandoffControl::cancel)
                val activeReleases =
                    settlement.snapshotMatchingInFlightReleasesLocked(accountRef, normalizedIds, normalizedHashes)
                val matchingHandles =
                    removeLocked { entry ->
                        entry.accountRef == accountRef &&
                            matchesRemovedHandoffTarget(
                                entry.messageIdHex,
                                entry.sourceMessageIdHex,
                                entry.ciphertextSha256,
                                normalizedIds,
                                normalizedHashes,
                            )
                    }
                val created = settlement.enqueueAsyncReleasesLocked(matchingHandles)
                Triple(matchingOpens, activeReleases, created)
            }
        return withContext(NonCancellable + ioDispatcher) {
            ownReleases.forEach { it.job?.start() }
            val joined = settlement.joinSettlingWork(opens, existingReleases + ownReleases, onFailure)
            val pendingOk =
                settlement.retryPendingCleanupsExcluding(
                    skipLeases = joined.attemptedLeases,
                    skipUris = joined.attemptedUris,
                    onFailure = onFailure,
                ) { it.matchesMessage(accountRef, normalizedIds, normalizedHashes) }
            joined.allSucceeded && pendingOk
        }
    }

    /** Rebinds active and in-flight leases tagged with [tempMessageIdHex] to their confirmed ID and hashes. */
    fun rebindMessageId(
        tempMessageIdHex: String,
        confirmedMessageIdHex: String,
        ciphertextSha256ByIndex: List<String> = emptyList(),
    ) {
        val tempKey = tempMessageIdHex.trim().lowercase(Locale.ROOT)
        val confirmed = confirmedMessageIdHex.trim()
        if (tempKey.isEmpty() || confirmed.isEmpty() || tempKey.equals(confirmed, ignoreCase = true)) return
        val releases =
            synchronized(stateLock) {
                fences.recordRebind(tempKey, confirmed, ciphertextSha256ByIndex)
                fences.rebindInFlightAcquisitions(inFlightAcquisitions, tempKey, confirmed, ciphertextSha256ByIndex)
                settlement.rebindInFlightReleasesLocked(tempKey, confirmed, ciphertextSha256ByIndex)
                val retiredRemoved =
                    fences.rebindTrackedHandles(trackedHandles, registry, tempKey, confirmed, ciphertextSha256ByIndex)
                settlement.enqueueAsyncReleasesLocked(retiredRemoved)
            }
        releases.forEach { it.job?.start() }
    }

    /** Retires every active/in-flight handoff across all accounts (used before Erase All App Data). */
    suspend fun retireAllAndAwait(onFailure: (String, Throwable) -> Unit = { _, _ -> }): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            val (opens, existingReleases, ownReleases) =
                synchronized(stateLock) {
                    globalGeneration.incrementAndGet()
                    val activeOpens = inFlightAcquisitions.toList()
                    activeOpens.forEach(InFlightHandoffControl::cancel)
                    val activeReleases = settlement.snapshotInFlightReleasesLocked()
                    val all =
                        (removeLocked { true } + registry.unregisterAll())
                            .distinctBy(RegisteredAttachmentHandoff::token)
                    val created = settlement.enqueueAsyncReleasesLocked(all)
                    Triple(activeOpens, activeReleases, created)
                }
            settlement.finishAwaitedRetirement(
                opens = opens,
                existingReleases = existingReleases,
                ownReleases = ownReleases,
                snapshotLateLocked = {
                    val existing = settlement.snapshotInFlightReleasesLocked()
                    val late =
                        (removeLocked { true } + registry.unregisterAll())
                            .distinctBy(RegisteredAttachmentHandoff::token)
                    existing to settlement.enqueueAsyncReleasesLocked(late)
                },
                matchesPending = { true },
                onFailure = onFailure,
            )
        }

    /** Retries pending native lease releases and failed URI revocations, optionally scoped to [accountRef]. */
    suspend fun retryPendingCleanups(
        accountRef: String? = null,
        onFailure: (String, Throwable) -> Unit = { _, _ -> },
    ): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            settlement.retryPendingCleanupsExcluding(emptySet(), emptySet(), onFailure) {
                accountRef == null || it.accountRef == accountRef
            }
        }

    /** True while [token] is tracked and registered. */
    @Suppress("MaxLineLength") // Kept as an expression body by ktlint's formatter.
    internal fun isHandleActive(token: String): Boolean = synchronized(stateLock) { trackedHandles.containsKey(token) } && registry.isRegistered(token)

    /** Snapshot of currently tracked dispatched bytes for tests and diagnostics. */
    internal fun dispatchedByteCount(): Long =
        synchronized(stateLock) {
            trackedHandles.values.filter { it.dispatched }.sumOf { it.entry.byteCount }
        }

    /** Snapshot of currently tracked active lease count for tests and diagnostics. */
    internal fun activeLeaseCount(): Int = synchronized(stateLock) { trackedHandles.size }

    /** Snapshot of pending retryable release lease IDs for tests. */
    internal fun pendingReleaseRetries(): Set<String> = settlement.pendingReleaseRetries()

    /** Atomically captures fences, publishes a lazy job into [inFlightAcquisitions], and runs [open] shielded. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("LongParameterList", "ReturnCount", "ThrowsCount", "TooGenericExceptionCaught")
    private suspend fun acquireShielded(
        accountRef: String,
        messageIdHex: String?,
        sourceMessageIdHex: String?,
        ciphertextSha256: String?,
        attachmentIndex: Int,
        messageFenceGeneration: Long?,
        isStillWanted: () -> Boolean,
        open: suspend (HandoffTransferControl) -> AttachmentHandoffFfi?,
    ): OwnedAttachmentHandoff? {
        val control = newControl()
        val inFlight =
            InFlightHandoffControl(
                accountRef = accountRef,
                messageIdHex = messageIdHex,
                sourceMessageIdHex = sourceMessageIdHex,
                ciphertextSha256 = ciphertextSha256,
                attachmentIndex = attachmentIndex,
                control = control,
            )
        val acquisition =
            try {
                synchronized(stateLock) {
                    admitAcquisitionLocked(inFlight, messageFenceGeneration, isStillWanted, control, open)
                }
            } catch (failure: Throwable) {
                inFlight.close()
                throw failure
            }
        if (acquisition == null) {
            inFlight.close()
            throw CancellationException("attachment handoff invalidated before open")
        }
        val callerClaimed = AtomicBoolean(false)
        acquisition.start()
        val outcome =
            try {
                acquisition.await()
            } catch (cancelled: CancellationException) {
                inFlight.cancel()
                acquisition.invokeOnCompletion {
                    if (callerClaimed.compareAndSet(false, true)) {
                        runCatching { acquisition.getCompleted().getOrNull() }
                            .getOrNull()
                            ?.let(::releaseUndispatched)
                    }
                }
                throw cancelled
            }
        if (!callerClaimed.compareAndSet(false, true)) {
            outcome.getOrNull()?.let(::releaseUndispatched)
            throw CancellationException("attachment handoff cancelled at delivery boundary")
        }
        return outcome.getOrThrow()
    }

    /** Captures fences and publishes a lazy shielded-open job into [inFlightAcquisitions] while holding [stateLock]. */
    @Suppress("ReturnCount")
    private fun admitAcquisitionLocked(
        inFlight: InFlightHandoffControl,
        messageFenceGeneration: Long?,
        isStillWanted: () -> Boolean,
        control: HandoffTransferControl,
        open: suspend (HandoffTransferControl) -> AttachmentHandoffFfi?,
    ): Deferred<Result<OwnedAttachmentHandoff?>>? {
        val context =
            AcquisitionContext(
                accountRef = inFlight.accountRef,
                messageIdHex = inFlight.messageIdHex,
                sourceMessageIdHex = inFlight.sourceMessageIdHex,
                ciphertextSha256 = inFlight.ciphertextSha256,
                attachmentIndex = inFlight.attachmentIndex,
                messageFenceGeneration = messageFenceGeneration,
                coordinatorRemovalGeneration = fences.currentRemovalGeneration(),
                accountGeneration = accountGeneration(inFlight.accountRef),
                globalGeneration = globalGeneration.get(),
                isStillWanted = isStillWanted,
            )
        fences.applyRecordedRebind(inFlight)
        if (inFlight.cancelRequested.get() || !isContextCurrentLocked(context, inFlight)) return null
        val lazyJob =
            coordinatorScope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                executeShieldedOpen(context, control, inFlight, open)
            }
        inFlight.job = lazyJob
        inFlightAcquisitions.add(inFlight)
        return lazyJob
    }

    /** Executes the native open, closes [inFlight] after settlement, and adopts or synchronously releases the lease. */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private suspend fun executeShieldedOpen(
        context: AcquisitionContext,
        control: HandoffTransferControl,
        inFlight: InFlightHandoffControl,
        open: suspend (HandoffTransferControl) -> AttachmentHandoffFfi?,
    ): Result<OwnedAttachmentHandoff?> =
        try {
            val record =
                try {
                    if (inFlight.cancelRequested.get()) {
                        return Result.failure(CancellationException("attachment handoff cancelled before open"))
                    }
                    open(control)
                } finally {
                    inFlight.close()
                }
            if (record == null) {
                Result.success(null)
            } else {
                adoptOpenedRecord(context, inFlight, record)
            }
        } catch (failure: Throwable) {
            if (inFlight.cancelRequested.get() && isHandoffTransferCancelledError(failure)) {
                Result.failure(CancellationException("attachment handoff cancelled", failure))
            } else {
                Result.failure(failure)
            }
        } finally {
            synchronized(stateLock) { inFlightAcquisitions.remove(inFlight) }
        }

    /** Atomically checks fences and registers [record] under [stateLock], releasing synchronously if invalidated. */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private suspend fun adoptOpenedRecord(
        context: AcquisitionContext,
        inFlight: InFlightHandoffControl,
        record: AttachmentHandoffFfi,
    ): Result<OwnedAttachmentHandoff?> {
        var registrationFailure: Throwable? = null
        val handle =
            synchronized(stateLock) {
                try {
                    fences.applyRecordedRebind(inFlight)
                    if (inFlight.cancelRequested.get() || !isContextCurrentLocked(context, inFlight)) {
                        null
                    } else {
                        OwnedAttachmentHandoff(this, registerRecordLocked(context, inFlight, record))
                    }
                } catch (failure: Throwable) {
                    registrationFailure = failure
                    null
                }
            }
        if (handle != null) return Result.success(handle)
        withContext(NonCancellable + ioDispatcher) {
            settlement.releaseNativeLeaseWithRetry(inFlight::releaseIdentity, record.lease) { _, failure ->
                inFlight.terminalReleaseLeaseId = record.lease
                inFlight.terminalReleaseFailure = failure
            }
        }
        val failure = registrationFailure ?: CancellationException("attachment handoff invalidated during open")
        return Result.failure(failure)
    }

    /** Registers [record] under a fresh opaque URI token and adds it to [trackedHandles] while holding [stateLock]. */
    @Throws(IOException::class)
    private fun registerRecordLocked(
        context: AcquisitionContext,
        inFlight: InFlightHandoffControl,
        record: AttachmentHandoffFfi,
    ): RegisteredAttachmentHandoff {
        require(record.byteCount <= Long.MAX_VALUE.toULong()) { "attachment handoff exceeds Android file size range" }
        val entry =
            registry.register(
                HandoffRegistrationRequest(
                    authority = authority,
                    leaseId = record.lease,
                    accountRef = context.accountRef,
                    file = File(record.path),
                    displayName = record.verification.exportFileName.ifBlank { record.fileName },
                    verifiedMime = record.verification.exportMime,
                    declaredMediaType = record.mediaType,
                    byteCount = record.byteCount.toLong(),
                    verification = record.verification,
                    messageIdHex = inFlight.messageIdHex,
                    sourceMessageIdHex = inFlight.sourceMessageIdHex,
                    ciphertextSha256 = inFlight.ciphertextSha256,
                    attachmentIndex = context.attachmentIndex,
                    allowedRoot = allowedRoot(),
                ),
            )
        trackedHandles[entry.token] = TrackedHandoff(entry = entry)
        return entry
    }

    /** Selects and removes the oldest prior dispatched handles exceeding byte or lease-count bounds. */
    private fun selectDispatchedEvictionsLocked(protectedTokens: Set<String>): List<RegisteredAttachmentHandoff> {
        val dispatched = trackedHandles.values.filter { it.dispatched }.sortedBy { it.dispatchSeq }
        var totalBytes = dispatched.sumOf { it.entry.byteCount }
        var totalCount = dispatched.size
        val evictable = dispatched.filter { it.entry.token !in protectedTokens }
        val evicted = mutableListOf<RegisteredAttachmentHandoff>()
        for (candidate in evictable) {
            if (totalBytes <= maxDispatchedBytes && totalCount <= maxDispatchedLeases) break
            trackedHandles.remove(candidate.entry.token)
            registry.unregister(candidate.entry.token)
            evicted += candidate.entry
            totalBytes = (totalBytes - candidate.entry.byteCount).coerceAtLeast(0L)
            totalCount -= 1
        }
        return evicted
    }

    /** Increments [accountRef]'s generation and cancels every in-flight acquisition for that account under lock. */
    private fun fenceAccountLocked(accountRef: String) {
        accountGenerations.computeIfAbsent(accountRef) { AtomicLong() }.incrementAndGet()
        inFlightAcquisitions.forEach { inFlight ->
            if (inFlight.accountRef == accountRef) inFlight.cancel()
        }
    }

    /** Removes and unregisters every tracked handle matching [match] while holding [stateLock]. */
    private fun removeLocked(match: (RegisteredAttachmentHandoff) -> Boolean): List<RegisteredAttachmentHandoff> {
        val removed = mutableListOf<RegisteredAttachmentHandoff>()
        val iterator = trackedHandles.entries.iterator()
        while (iterator.hasNext()) {
            val (token, tracked) = iterator.next()
            if (match(tracked.entry)) {
                iterator.remove()
                registry.unregister(token)
                removed += tracked.entry
            }
        }
        return removed
    }

    /** Returns the current invalidation generation for [accountRef]. */
    private fun accountGeneration(accountRef: String): Long = accountGenerations[accountRef]?.get() ?: 0L

    /** Verifies account, global, coordinator-removal, publication, and caller fences while holding [stateLock]. */
    private fun isContextCurrentLocked(
        context: AcquisitionContext,
        inFlight: InFlightHandoffControl,
    ): Boolean {
        if (context.globalGeneration != globalGeneration.get()) return false
        if (context.accountGeneration != accountGeneration(context.accountRef)) return false
        val since = if (inFlight.rebound) 0L else context.coordinatorRemovalGeneration
        val removed =
            fences.hasMatchingRemoval(
                context.accountRef,
                inFlight.messageIdHex,
                inFlight.sourceMessageIdHex,
                inFlight.ciphertextSha256,
                since,
            )
        if (removed) return false
        val pubCurrent =
            isPublicationFenceCurrent(
                context,
                inFlight.messageIdHex,
                inFlight.sourceMessageIdHex,
                inFlight.ciphertextSha256,
                inFlight.rebound,
            )
        return pubCurrent && context.isStillWanted()
    }
}
