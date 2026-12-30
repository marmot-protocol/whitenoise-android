@file:Suppress("TooManyFunctions") // Cohesive plaintext cache lookup, miss-gating, and native acquisition helpers.

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.media.readWithin
import dev.ipf.whitenoise.android.media.requirePreview
import dev.ipf.whitenoise.android.media.useClosingOffMain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Checks L1, hydrated L2, then L1 again to cover a concurrent cache publication. */
internal suspend fun resolveAttachmentCacheAvailability(
    cacheKey: String,
    memoryContains: (String) -> Boolean,
    diskContains: suspend (String) -> Boolean,
): Boolean =
    withContext(Dispatchers.Main.immediate) { memoryContains(cacheKey) } ||
        withContext(Dispatchers.IO) { diskContains(cacheKey) } ||
        withContext(Dispatchers.Main.immediate) { memoryContains(cacheKey) }

/**
 * Resolves every byte-returning consumer through the same native-aware retained-media owner, then copies at most
 * [maxBytes] of the retained source onto the heap. A larger source is rejected with
 * [dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException] before any array is allocated, and
 * stays retained for the file-backed consumers. A native source declaring more than [maxBytes] is refused from
 * that declaration without being copied into a lease first. The lease is closed whether the copy completes, fails
 * or is cancelled. [onCacheMiss] admits caller-owned durable work only after every retained source misses.
 */
@Suppress(
    "LongParameterList",
    "MissingUseCall",
) // Byte budget, durable intent and miss-only admission are independent; useClosingOffMain closes the source.
internal suspend fun WhiteNoiseAppState.downloadAttachmentPlaintext(
    request: AttachmentTransferRequest,
    reference: MediaAttachmentReferenceFfi,
    priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
    persistInteractiveIntent: Boolean = true,
    maxBytes: Long = ATTACHMENT_PRESENTATION_MAX_BYTES,
    allowAutomaticNetwork: () -> Boolean = { true },
    automaticNetworkHold: () -> AutomaticAttachmentHold? = {
        if (allowAutomaticNetwork()) null else AutomaticAttachmentHold.PendingInvite
    },
    onCacheMiss: suspend () -> Unit = {},
): ByteArray =
    downloadAttachmentPlaintextSource(
        request = request,
        reference = reference,
        priority = priority,
        persistInteractiveIntent = persistInteractiveIntent,
        readBudget = maxBytes,
        allowAutomaticNetwork = allowAutomaticNetwork,
        automaticNetworkHold = automaticNetworkHold,
        onCacheMiss = onCacheMiss,
    ).useClosingOffMain { source ->
        // A file-card tap only downloads a document. Its chosen reader verifies the source on the next tap.
        if (MediaReferenceSupport.isImageMedia(reference)) source.requirePreview("image/*")
        source.readWithin(maxBytes)
    }

/**
 * Returns bounded memory or an owner-private file lease that the caller must close.
 *
 * [readBudget] is set only by byte-returning callers: a file retained by MarmotKit, or the user's own upload in the
 * host disk cache, whose recorded size is larger is returned as [AttachmentPlaintext.Oversized] instead of a full
 * lease, after the same bookkeeping as any retained source.
 * [allowAutomaticNetwork] and [automaticNetworkHold] gate uncached automatic fetches so opened pending invites and
 * blocked senders still serve already-local bytes while refusing automatic network transfers. [onCacheMiss]
 * precedes acquisition, never a retained read.
 * The request's Cancel ticket is taken before the cache probes, so a Cancel made while they run also refuses
 * every native admission and shared owner the request would use.
 * [allowNativeDemand] is checked at the engine boundary for scoped callers whose shared owner can outlive them.
 */
@Suppress(
    "UnusedParameter",
    "LongMethod",
    "LongParameterList",
    "MissingUseCall",
) // Cache, acquisition, and telemetry spans share one retained-source boundary; caller owns and closes the lease.
internal suspend fun WhiteNoiseAppState.downloadAttachmentPlaintextSource(
    request: AttachmentTransferRequest,
    reference: MediaAttachmentReferenceFfi,
    priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
    persistInteractiveIntent: Boolean = true,
    demandIntent: AttachmentDemandIntent = AttachmentDemandIntent.Join,
    readBudget: Long? = null,
    allowAutomaticNetwork: () -> Boolean = { true },
    automaticNetworkHold: () -> AutomaticAttachmentHold? = {
        if (allowAutomaticNetwork()) null else AutomaticAttachmentHold.PendingInvite
    },
    onCacheMiss: suspend () -> Unit = {},
    requireVerification: Boolean = false,
    allowNativeDemand: (() -> Boolean)? = null,
): AttachmentPlaintext {
    val diagnostics = AttachmentFetchDiagnostics.begin(priority)
    val nativeBodyUnreadable = AtomicBoolean(false)
    val openNative = nativeAttachmentOpener(readBudget) { nativeBodyUnreadable.set(true) }
    val cacheKey = request.run { mediaCacheKey(accountRef, groupIdHex, messageIdHex, attachmentIndex) }
    val bodyToken = AttachmentBodyFence.capture(request.accountRef)
    val ticket = attachmentUserActions.ticket()
    if (allowNativeDemand == null) promoteQueuedAttachmentAcquisition(cacheKey, priority, demandIntent, ticket)
    return diagnostics.recordAttachmentFetchOutcome {
        resolveAttachmentPlaintext(
            loadMemory = {
                measureCacheRead(diagnostics, PerformancePhase.ATTACHMENT_MEMORY_LOOKUP) {
                    withContext(Dispatchers.Main.immediate) { cachedMediaPlaintext(cacheKey) }
                }
            },
            loadDisk = { cancellationCheck, onAcquired ->
                measureCacheRead(diagnostics, PerformancePhase.ATTACHMENT_DISK_LOOKUP) {
                    outgoingAttachmentCachePublications.await(cacheKey)
                    loadAttachmentDiskPlaintext(cacheKey, readBudget, cancellationCheck, onAcquired)
                }
            },
            cacheMemory = { bytes ->
                // A Save only copies the bytes out and can outlive an account switch, so it leaves none here.
                if (!AttachmentSaveSettlement.isSaving()) {
                    withContext(Dispatchers.Main.immediate) { cacheMediaPlaintext(cacheKey, bytes, bodyToken) }
                }
            },
            clearInteractiveIntent = {
                clearInteractiveAttachmentIntentAfterSuccess(request, priority, persistInteractiveIntent)
            },
            loadNative = { openNative(request) },
            loadVerification = verificationLoader(request, requireVerification),
            preferNative = outgoingAttachmentCachePublications.isPending(cacheKey),
            loadMiss = {
                loadAttachmentPlaintextMiss(
                    cacheKey = cacheKey,
                    request = request,
                    priority = priority,
                    persistInteractiveIntent = persistInteractiveIntent,
                    demandIntent = demandIntent,
                    diagnostics = diagnostics,
                    openNative = openNative,
                    ticket = ticket,
                    automaticNetworkHold = automaticNetworkHold,
                    onCacheMiss = onCacheMiss,
                    allowNativeDemand = allowNativeDemand,
                    redownloadUnreadableNative = nativeBodyUnreadable.get(),
                )
            },
        ).also {
            diagnostics?.phase(
                phase = PerformancePhase.ATTACHMENT_PLAINTEXT_READY,
                layer = PerformanceLayer.STORAGE,
            )
        }
    }
}

@Suppress("MissingUseCall") // Caller owns and closes the returned plaintext lease.
private fun WhiteNoiseAppState.nativeAttachmentOpener(
    budget: Long?,
    onBodyReadFailure: () -> Unit = {},
): suspend (AttachmentTransferRequest) -> AttachmentPlaintext? =
    { openNativeAttachment(it, budget, onBodyReadFailure = onBodyReadFailure) }

private fun WhiteNoiseAppState.verificationLoader(
    request: AttachmentTransferRequest,
    requireVerification: Boolean,
): (suspend () -> AttachmentVerificationFfi?)? =
    if (requireVerification) {
        { retainedAsset(request)?.verification }
    } else {
        null
    }

/** Handles a cache miss after all local tiers miss, gating automatic network fetches before acquisition starts. */
@Suppress(
    "LongParameterList",
    "MissingUseCall",
) // Carries the exact miss-acquisition context from downloadAttachmentPlaintextSource; caller owns the lease.
private suspend fun WhiteNoiseAppState.loadAttachmentPlaintextMiss(
    cacheKey: String,
    request: AttachmentTransferRequest,
    priority: AttachmentDownloadPriority,
    persistInteractiveIntent: Boolean,
    demandIntent: AttachmentDemandIntent,
    diagnostics: AttachmentFetchDiagnostics?,
    openNative: suspend (AttachmentTransferRequest) -> AttachmentPlaintext?,
    ticket: Long,
    automaticNetworkHold: () -> AutomaticAttachmentHold?,
    onCacheMiss: suspend () -> Unit,
    allowNativeDemand: (() -> Boolean)?,
    redownloadUnreadableNative: Boolean = false,
): AttachmentPlaintext {
    val tappedDuringProbe = currentCoroutineContext()[AttachmentTapSignal]?.joined?.invoke() == true
    val hold =
        if (priority == AttachmentDownloadPriority.Automatic && !tappedDuringProbe) {
            automaticNetworkHold()
        } else {
            null
        }
    if (hold != null) {
        throw AttachmentAutomaticPolicyDeferredException(
            type = null,
            hold = hold,
        )
    }
    if (attachmentUserActions.admissible(cacheKey, ticket)) onCacheMiss()
    diagnostics?.phase(
        phase = PerformancePhase.ATTACHMENT_ACQUISITION_START,
        result = PerformanceResult.PENDING,
        layer = PerformanceLayer.MDK,
    )
    return measureHostPerformance(HostPerformanceOperationFfi.MEDIA_LOAD) {
        acquireAttachmentPlaintextSource(
            cacheKey = cacheKey,
            request = request,
            priority = priority,
            persistInteractiveIntent = persistInteractiveIntent,
            demandIntent = demandIntent,
            diagnostics = diagnostics,
            openNative = openNative,
            ticket = ticket,
            allowNativeDemand = allowNativeDemand,
            redownloadUnreadableNative = redownloadUnreadableNative,
        )
    }
}

/** Measures a cache-tier probe and records hit/miss diagnostics on the same boundary. */
private suspend inline fun <T> WhiteNoiseAppState.measureCacheRead(
    diagnostics: AttachmentFetchDiagnostics?,
    phase: PerformancePhase,
    crossinline block: suspend () -> T?,
): T? {
    val startedAtMs = diagnostics?.startSpan()
    return measureHostPerformance(HostPerformanceOperationFfi.MEDIA_CACHE_READ) {
        block().also { cached ->
            diagnostics?.phase(
                phase = phase,
                result = if (cached == null) PerformanceResult.PENDING else PerformanceResult.SUCCESS,
                layer = PerformanceLayer.STORAGE,
                durationMs = startedAtMs?.let { diagnostics.startSpan() - it } ?: 0L,
            )
        }
    }
}

/** Records only closed success, cancellation, or failure shape around one fetch. */
@Suppress("TooGenericExceptionCaught") // This boundary intentionally classifies every non-cancellation failure.
private suspend fun AttachmentFetchDiagnostics?.recordAttachmentFetchOutcome(
    block: suspend () -> AttachmentPlaintext,
): AttachmentPlaintext =
    try {
        block()
    } catch (throwable: Throwable) {
        val result =
            if (throwable is CancellationException) PerformanceResult.DROPPED else PerformanceResult.FAILURE
        this?.phase(phase = PerformancePhase.ATTACHMENT_FETCH_FAILED, result = result)
        throw throwable
    }

/** Moves an already-shared automatic owner before cache probes can let another queued transfer win. */
private fun WhiteNoiseAppState.promoteQueuedAttachmentAcquisition(
    cacheKey: String,
    priority: AttachmentDownloadPriority,
    demandIntent: AttachmentDemandIntent,
    ticket: Long,
) {
    if (
        priority == AttachmentDownloadPriority.Interactive &&
        demandIntent != AttachmentDemandIntent.Observe &&
        hasActiveAttachmentAcquisition(cacheKey)
    ) {
        downloads.promoteAdmittedAttachmentAcquisition(cacheKey) { attachmentUserActions.admissible(cacheKey, ticket) }
    }
}

/**
 * Loads one Android-retained cache entry while exposing lease acquisition to cancellation cleanup. An entry whose
 * recorded size exceeds [readBudget] comes back as [AttachmentPlaintext.Oversized] without being decrypted.
 */
@Suppress("MissingUseCall") // Ownership passes to the reader, and an oversized answer holds nothing to release.
private suspend fun WhiteNoiseAppState.loadAttachmentDiskPlaintext(
    cacheKey: String,
    readBudget: Long?,
    cancellationCheck: () -> Unit,
    onAcquired: (AttachmentPlaintext?) -> Unit,
): AttachmentPlaintext? =
    withContext(Dispatchers.IO) {
        val size = readBudget?.let { diskMediaCache.plaintextSizeOf(cacheKey) }
        if (readBudget != null && size != null && size > readBudget) {
            return@withContext AttachmentPlaintext.Oversized(size, readBudget)
        }
        val loaded =
            diskMediaCache.getIfSmall(cacheKey)?.let(AttachmentPlaintext::Bytes)
                ?: diskMediaCache
                    .materialize(cacheKey, cancellationCheck)
                    ?.let(AttachmentPlaintext::Lease)
        onAcquired(loaded)
        loaded
    }

/** Clears durable interactive demand only for a successfully fulfilled explicit request. */
private fun WhiteNoiseAppState.clearInteractiveAttachmentIntentAfterSuccess(
    request: AttachmentTransferRequest,
    priority: AttachmentDownloadPriority,
    persistInteractiveIntent: Boolean,
) {
    if (priority == AttachmentDownloadPriority.Interactive && persistInteractiveIntent) {
        clearInteractiveAttachmentDownloadIntent(request)
    }
}

/**
 * Shares network-path selection, then gives each native consumer an independent plaintext lease through its own
 * [openNative], so one consumer's read budget never decides what another consumer receives. Every native admission
 * it makes carries the request's Cancel [ticket].
 */
@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.acquireAttachmentPlaintextSource(
    cacheKey: String,
    request: AttachmentTransferRequest,
    priority: AttachmentDownloadPriority,
    persistInteractiveIntent: Boolean,
    demandIntent: AttachmentDemandIntent,
    diagnostics: AttachmentFetchDiagnostics?,
    openNative: suspend (AttachmentTransferRequest) -> AttachmentPlaintext?,
    ticket: Long,
    allowNativeDemand: (() -> Boolean)?,
    redownloadUnreadableNative: Boolean = false,
): AttachmentPlaintext {
    // An automatic transfer a tap joined while it probed the caches acquires as the tap's own (#4901).
    val tapSignal = currentCoroutineContext()[AttachmentTapSignal]
    var acquiring = if (tapSignal?.joined?.invoke() == true) AttachmentDownloadPriority.Interactive else priority
    promoteActiveAttachmentAcquisition(cacheKey, request, acquiring, demandIntent, ticket)
    val acquiredNative = AtomicBoolean(false)
    var onOwnerFailed: () -> Unit = {}
    val acquire: suspend (AttachmentDownloadPriority) -> AttachmentAcquisitionOutcome = { asked ->
        val foreground = isForegroundAutomatic(asked, demandIntent)
        val admissible = { attachmentUserActions.admissible(cacheKey, ticket) }
        val owner =
            downloads.memoizedAttachmentAcquisition(cacheKey, request, asked, foreground, admissible) {
                val target = resolveNativeAttachmentTarget(request) ?: throw AttachmentReferenceNotReadyException()
                val qualifiedRequest = request.copy(sourceMessageIdHex = target.sourceMessageIdHex)
                if (redownloadUnreadableNative || !hasNativeAttachment(qualifiedRequest)) {
                    // A tap that lands as this owner registers counts too, though it found no owner to promote.
                    acquireNativeAttachment(
                        qualifiedRequest,
                        asked,
                        demandIntent,
                        diagnostics,
                        ticket,
                        redownloadUnreadableNative = redownloadUnreadableNative,
                        allowNativeDemand = allowNativeDemand,
                    ) {
                        downloads.acquisitionEscalated(cacheKey) || tapSignal?.joined?.invoke() == true
                    }
                    acquiredNative.set(true)
                }
                AttachmentAcquisitionOutcome.NativeRetained(qualifiedRequest)
            }
        // Notify mounted idle tiles only after the memoized owner retires and releases its download permit.
        owner.invokeOnCompletion { cause ->
            if (cause == null && acquiredNative.compareAndSet(true, false)) bumpMediaCacheRevision()
            if (cause != null) onOwnerFailed()
        }
        owner.await()
    }
    val resolved =
        retiringFailedInPlaceDownload(request, { acquiring }, persistInteractiveIntent) { markOwnerFailed ->
            onOwnerFailed = markOwnerFailed
            acquireOrRecoverByTap(
                tapped = { acquiring == AttachmentDownloadPriority.Interactive || tapSignal?.joined?.invoke() == true },
            ) { recovering ->
                if (recovering) acquiring = AttachmentDownloadPriority.Interactive
                try {
                    acquire(acquiring)
                } catch (deferred: NativeBatchTransferDeferredException) {
                    // A non-batch reader that joined the same owner can keep observing the native transfer.
                    if (demandIntent == AttachmentDemandIntent.BatchJoin) throw deferred
                    acquire(acquiring)
                }
            }
        }
    return materializeAttachmentAcquisition(
        outcome = resolved,
        openNative = openNative,
        afterSuccess = {
            clearInteractiveAttachmentIntentAfterSuccess(request, acquiring, persistInteractiveIntent)
        },
    )
}

/**
 * Promotes an existing automatic native job without resetting its retry budget or backoff. A file bubble tapped while
 * its automatic download runs calls this too, so the tap asks MDK explicitly instead of only joining (#4901).
 */
internal suspend fun WhiteNoiseAppState.promoteActiveAttachmentAcquisition(
    cacheKey: String,
    request: AttachmentTransferRequest,
    priority: AttachmentDownloadPriority,
    demandIntent: AttachmentDemandIntent,
    ticket: Long,
) {
    val owner = downloads.inFlightAttachmentAcquisitions.owner(cacheKey)
    val automaticOwner = downloads.inFlightAttachmentAcquisitions.isAutomatic(cacheKey)
    val promotes = priority == AttachmentDownloadPriority.Interactive && demandIntent != AttachmentDemandIntent.Observe
    if (!promotes || owner == null || !automaticOwner) return
    val admissible = { attachmentUserActions.admissible(cacheKey, ticket) }
    val admitted = downloads.promoteAdmittedAttachmentAcquisition(cacheKey, admissible)
    // A registered owner can still be waiting behind the bounded host gate. Promotion moves it to the front and marks
    // it escalated, so its own demand asks MDK explicitly once it owns a permit; native has nothing to escalate yet.
    if (!admitted) return
    resolveNativeAttachmentTarget(request)?.let { target ->
        if (hasNativeAttachment(request.copy(sourceMessageIdHex = target.sourceMessageIdHex))) return@let
        try {
            // On the owner's behalf in the attachment's Cancel/Retry lane, so a Cancel of it drops or awaits this.
            attachmentUserActions.admit(cacheKey, ticket, owner) {
                // Promotion is advisory. The joined automatic owner remains authoritative
                // even when native priority escalation is temporarily unavailable.
                runCatchingCancellable {
                    marmotIo { requestExplicitAttachment(request.accountRef, request.groupIdHex, target.toFfi()) }
                }
            }
        } catch (_: AttachmentAdmissionCancelledException) {
            // The owner ended on its own; the caller's own acquisition takes over. A Cancel made after this request
            // began throws AttachmentTransferCancelledByUserException instead, ending the caller's request with it.
        }
    }
}

/** Clears durable demand only after the selected retained source is open and caller-owned. */
internal suspend fun materializeAttachmentAcquisition(
    outcome: AttachmentAcquisitionOutcome,
    openNative: suspend (AttachmentTransferRequest) -> AttachmentPlaintext?,
    afterSuccess: suspend () -> Unit,
): AttachmentPlaintext {
    val source =
        when (outcome) {
            is AttachmentAcquisitionOutcome.LegacyBytes -> AttachmentPlaintext.Bytes(outcome.bytes)
            is AttachmentAcquisitionOutcome.NativeRetained ->
                openNative(outcome.request)
                    ?: throw IOException("native attachment acquisition completed without retained bytes")
        }
    var completed = false
    try {
        afterSuccess()
        completed = true
        return source
    } finally {
        if (!completed) source.close()
    }
}

/**
 * Chooses Android cache or canonical native plaintext before admitting acquisition, and transfers
 * lease ownership to the caller only after all post-load bookkeeping succeeds.
 * Pending outgoing host writes may prefer native retention; a native miss still waits
 * for the matching disk publication before acquisition can start.
 * `loadDisk` must invoke its acquisition callback before crossing back from the
 * dispatcher where the source was acquired, so cancellation can close it.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun resolveAttachmentPlaintext(
    loadMemory: suspend () -> ByteArray?,
    loadDisk: suspend (
        cancellationCheck: () -> Unit,
        onAcquired: (AttachmentPlaintext?) -> Unit,
    ) -> AttachmentPlaintext?,
    cacheMemory: suspend (ByteArray) -> Unit,
    clearInteractiveIntent: suspend () -> Unit,
    loadMiss: suspend () -> AttachmentPlaintext,
    loadNative: suspend () -> AttachmentPlaintext? = { null },
    loadVerification: (suspend () -> AttachmentVerificationFfi?)? = null,
    preferNative: Boolean = false,
): AttachmentPlaintext {
    val memory = loadMemory()
    val callerContext = currentCoroutineContext()
    var source: AttachmentPlaintext? = null
    var pendingSource: AttachmentPlaintext? = null
    try {
        source =
            memory?.let(AttachmentPlaintext::Bytes)
                ?: (if (preferNative) loadNative() else null)
                ?: loadDisk(
                    { callerContext.ensureActive() },
                    { pendingSource = it },
                )
                ?: (if (preferNative) null else loadNative())
        pendingSource = null
        source = attachVerificationOrClose(source, loadVerification)
        source?.let { resolved ->
            if (resolved is AttachmentPlaintext.Bytes && memory == null) {
                cacheMemory(resolved.bytes)
            }
            clearInteractiveIntent()
            return resolved
        }
    } catch (error: Throwable) {
        (source ?: pendingSource)?.close()
        throw error
    }
    return loadMiss()
}

/** Attaches MDK's retained verdict to an unverified host-cache hit, or closes it so callers fall through to MDK. */
@Suppress("MissingUseCall") // Caller owns and closes the returned plaintext lease.
private suspend fun attachVerificationOrClose(
    source: AttachmentPlaintext?,
    loadVerification: (suspend () -> AttachmentVerificationFfi?)?,
): AttachmentPlaintext? =
    if (source == null || source.verification != null || loadVerification == null) {
        source
    } else {
        val verdict = loadVerification()
        if (verdict != null) {
            source.withVerification(verdict)
        } else {
            source.close()
            null
        }
    }
