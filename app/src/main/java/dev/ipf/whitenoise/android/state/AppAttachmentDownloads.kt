package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.work.NetworkType
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.attachmentCacheAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long durable automatic work waits for the native runtime to apply the live approval before retrying. */
internal const val NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS = 10_000L

/** Automatic requests made per durable run before a refusal or a lasting pause becomes a retryable failure. */
private const val AUTOMATIC_ADMISSION_ATTEMPTS = 2

/** Callbacks [AppAttachmentDownloads] needs from the process-wide app state. */
internal interface AppAttachmentDownloadsHost {
    /** Read live on every use: the retained-original store can be replaced after construction. */
    val diskMediaCache: DiskByteCache

    /** Read live on every use: the native approval tracker can be replaced after construction. */
    val nativeAttachmentPermissions: NativeAttachmentPermissions

    /** Reads the main-thread L1 plaintext tier. */
    fun cachedMediaPlaintext(cacheKey: String): ByteArray?

    /** Publishes [plaintext] to the main-thread L1 plaintext tier and reports whether it was retained. */
    fun cacheMediaPlaintext(
        cacheKey: String,
        plaintext: ByteArray,
        bodyToken: AttachmentBodyFence.Token?,
    ): Boolean

    /** Begins a host performance telemetry attempt for [operation]. */
    fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt

    /** Reads the live automatic-download policy for [accountRef]. */
    fun automaticAttachmentPolicy(accountRef: String): AutomaticAttachmentPolicy

    /**
     * Checks source authorization (confirmed accepted group and unblocked sender) before automatic attachment
     * download execution, returning a hold when unauthorized or unreadable.
     */
    suspend fun automaticAttachmentSourceHold(
        accountRef: String,
        groupIdHex: String,
        senderAccountIdHex: String?,
    ): AutomaticAttachmentHold?

    /** Starts a native-permission refresh unless one under the latest revision is already applying. */
    fun refreshAfterSettleTimeout()
}

/**
 * Owns the in-flight attachment download memoization, the acquisition registry and the
 * automatic-download admission loop that [WhiteNoiseAppState] used to hold inline.
 */
@Suppress("TooManyFunctions") // One cohesive download owner; each function is a small memo, cancel or admission step.
internal class AppAttachmentDownloads(
    private val mutationsScope: CoroutineScope,
    private val host: AppAttachmentDownloadsHost,
) {
    // In-flight attachment downloads, keyed by the mediaCacheKey. Routed
    // through `mutationsScope` so the FFI download continues even when the
    // calling screen disposes (e.g., user tapped a file then swiped away).
    // Memoized so a re-entry / sibling tile / retry tap shares the same
    // Deferred instead of spawning a second Blossom fetch.
    internal val inFlightDownloads = mutableMapOf<String, Deferred<ByteArray>>()
    private val inFlightDownloadsLock = Any()

    // Bound attachment fetches without making a visible album wait for one
    // network/decrypt round-trip per tile. The gate still prevents an
    // unbounded burst from swamping the Blossom / FFI stack, and bounded
    // retries keep transient queued-behind failures from sticking tiles in
    // `failed` before the user has a chance to see the media.
    internal val receiptDownloads = ReceiptAttachmentDownloads(mutationsScope)
    internal val attachmentDownloadGate = AttachmentDownloadGate()
    internal val inFlightAttachmentAcquisitions = InFlightAttachmentAcquisitions(mutationsScope, attachmentDownloadGate)

    /**
     * Cancels every in-flight download (their Deferred may hold plaintext or a retained-media outcome) and drops
     * both indexes so the next session starts cold. Only a fetch that a running Save needs goes on: an account switch
     * does not stop a Save, while Sign out and Sign Out & Wipe have stopped the account's Saves by now.
     */
    internal fun cancelAll() {
        receiptDownloads.cancelAll()
        synchronized(inFlightDownloadsLock) {
            inFlightDownloads.values.forEach { it.cancel() }
            inFlightDownloads.clear()
        }
        inFlightAttachmentAcquisitions.cancelAll(keep = AttachmentSaveSettlement::needsFetch)
    }

    /** Cancels the fetches of [accountRef], which is wiped while another account is on screen. */
    internal fun cancelAccount(accountRef: String) {
        inFlightAttachmentAcquisitions.cancelAll(keep = { attachmentCacheAccount(it) != accountRef })
    }

    /**
     * Memoize an in-flight attachment download keyed on [cacheKey] and route
     * the work through [mutationsScope] so it survives caller cancellation
     * (e.g. the user tapped a file and swiped away). Concurrent callers for
     * the same key share the same Deferred; the entry is dropped when the
     * Deferred completes so a later retry can re-attempt. Recheck both cache
     * tiers after admission: the caller's earlier miss can become stale while
     * another owner publishes or this request waits for a permit.
     */
    internal fun memoizedDownload(
        cacheKey: String,
        request: AttachmentTransferRequest,
        priority: AttachmentDownloadPriority,
        block: suspend CoroutineScope.() -> ByteArray,
    ): Deferred<ByteArray> {
        synchronized(inFlightDownloadsLock) {
            inFlightDownloads[cacheKey]?.takeIf { it.isActive }?.let { active ->
                if (priority == AttachmentDownloadPriority.Interactive) {
                    attachmentDownloadGate.promote(cacheKey)
                }
                return active
            }
            val deferred =
                mutationsScope.async {
                    // Cap concurrent attachment fetches so an N-tile album
                    // doesn't saturate the underlying network or Blossom
                    // stack. MDK already walks every eligible locator with its
                    // own timeout; repeating that complete operation here made
                    // one bad endpoint look like a multi-minute spinner. A
                    // durable worker may perform one later, backed-off attempt.
                    // The gate is acquired inside the Deferred so callers only
                    // suspend at `await()`.
                    val downloadScope = this
                    attachmentDownloadGate.withPermit(
                        key = cacheKey,
                        accountRef = request.accountRef,
                        priority = priority,
                    ) {
                        val bodyToken = AttachmentBodyFence.capture(request.accountRef)
                        host.cachedMediaPlaintext(cacheKey)
                            ?: bodyToken?.let { token ->
                                withContext(Dispatchers.IO) { host.diskMediaCache.get(cacheKey) }
                                    ?.also { host.cacheMediaPlaintext(cacheKey, it, token) }
                            }
                            // Publication can also win while the disk lookup
                            // is suspended. L1 remains confined to this scope.
                            ?: host.cachedMediaPlaintext(cacheKey)
                            ?: downloadScope.block()
                    }
                }
            inFlightDownloads[cacheKey] = deferred
            // Drop the map entry via `invokeOnCompletion` (fires AFTER the
            // Deferred has transitioned to completed/cancelled — a `finally`
            // inside `async`'s body races against that transition and can
            // observe `isCompleted == false`, leaking the entry. A completed
            // Deferred<ByteArray> retains the plaintext result, so a leaked
            // entry keeps the bytes alive forever). Identity check ensures
            // a concurrent retry that registered a fresh Deferred under the
            // same key survives.
            deferred.invokeOnCompletion {
                synchronized(inFlightDownloadsLock) {
                    if (inFlightDownloads[cacheKey] === deferred) {
                        inFlightDownloads.remove(cacheKey)
                    }
                }
            }
            return deferred
        }
    }

    /**
     * Chooses and owns exactly one network path before any native or legacy acquisition starts. A later explicit tap
     * joins an automatic owner and promotes it instead of starting MarmotKit beside the already-running legacy
     * download. A [foreground] request, one a visible bubble made, queues ahead of background automatic work. Work
     * [admissible] refuses, which a user Cancel superseded, neither joins nor registers an owner.
     */
    @Suppress("LongParameterList") // The admission check joins the existing owner identity and priority inputs.
    internal fun memoizedAttachmentAcquisition(
        cacheKey: String,
        request: AttachmentTransferRequest,
        priority: AttachmentDownloadPriority,
        foreground: Boolean = false,
        admissible: () -> Boolean = { true },
        skipWhenOwned: Boolean = false,
        block: suspend CoroutineScope.() -> AttachmentAcquisitionOutcome,
    ): Deferred<AttachmentAcquisitionOutcome> =
        inFlightAttachmentAcquisitions.acquire(cacheKey, priority, foreground, admissible, skipWhenOwned) {
            val owner = this
            val queueAttempt = host.beginHostPerformance(HostPerformanceOperationFfi.MEDIA_QUEUE_WAIT)
            try {
                attachmentDownloadGate.withPermit(cacheKey, request.accountRef, priority, foreground) {
                    queueAttempt.success()
                    val cached =
                        host.cachedMediaPlaintext(cacheKey)
                            ?: withContext(Dispatchers.IO) { host.diskMediaCache.getIfSmall(cacheKey) }
                            ?: host.cachedMediaPlaintext(cacheKey)
                    cached?.let(AttachmentAcquisitionOutcome::LegacyBytes) ?: owner.block()
                }
            } catch (timeout: TimeoutCancellationException) {
                queueAttempt.timeout()
                throw timeout
            } catch (cancellation: CancellationException) {
                queueAttempt.cancel()
                throw cancellation
            } catch (
                // Records the failure, then rethrows it unchanged.
                @Suppress("TooGenericExceptionCaught") throwable: Throwable,
            ) {
                queueAttempt.failure()
                throw throwable
            } finally {
                queueAttempt.unavailable()
            }
        }

    /** Exposes only active owner lifetime, never a second retained attachment record. */
    @Suppress("MaxLineLength") // Kept as an expression body by ktlint's formatter.
    internal fun hasActiveAttachmentAcquisition(cacheKey: String): Boolean =
        inFlightAttachmentAcquisitions.isActive(cacheKey)

    /**
     * Promotes a queued owner, marks it escalated so its own demand asks MDK explicitly once it runs, and reports
     * whether native work is already admitted for that identity.
     */
    internal fun promoteAdmittedAttachmentAcquisition(
        cacheKey: String,
        admissible: () -> Boolean,
    ): Boolean {
        // Marked before the admission read, so an owner admitted in between still sees the tap when its demand runs.
        inFlightAttachmentAcquisitions.escalate(cacheKey, admissible)
        return attachmentDownloadGate.isAdmitted(cacheKey)
    }

    /** Whether a tap escalated the active acquisition of [cacheKey]. */
    internal fun acquisitionEscalated(cacheKey: String): Boolean = inFlightAttachmentAcquisitions.isEscalated(cacheKey)

    /**
     * Cancels one account-scoped memoized source attempt after its forwarding
     * owner times out or is cancelled. The identity-safe completion hook leaves
     * any newer retry registered under the same cache key intact.
     */
    internal fun cancelMemoizedAttachmentDownload(request: AttachmentTransferRequest): Boolean {
        val cacheKey =
            mediaCacheKey(
                request.accountRef,
                request.groupIdHex,
                request.messageIdHex,
                request.attachmentIndex,
            )
        val active =
            synchronized(inFlightDownloadsLock) {
                inFlightDownloads[cacheKey]?.takeIf { it.isActive }
            }
        active?.cancel(CancellationException("forward attachment preparation stopped"))
        return active != null
    }

    /**
     * Runs automatic [download] once the live policy allows [type], the group is confirmed accepted and its
     * sender is confirmed unblocked, and the native runtime holds that approval. A network change revokes
     * approval before re-evaluating it, and a request that lands in that window is refused without recording
     * demand, so a refusal is asked again once the host's approval has moved on. A refusal under an unchanged
     * approval that allows the type is MDK's own final answer, such as a size cap, and ends the work. A
     * transfer MDK keeps paused, usually because its type was turned off mid-download, is re-admitted the same
     * way after it frees its download slot.
     */
    internal suspend fun downloadAutomaticAttachment(
        request: AttachmentTransferRequest,
        senderAccountIdHex: String?,
        type: MediaAutoDownloadType?,
        download: suspend () -> Unit,
    ) {
        repeat(AUTOMATIC_ADMISSION_ATTEMPTS) {
            val revision = awaitAutomaticAttachmentAdmission(request, senderAccountIdHex, type)
            try {
                download()
                return
            } catch (blocked: NativeAttachmentTerminalException) {
                val currentRevision = host.nativeAttachmentPermissions.appliedRevision(request.accountRef)
                val refusalMatchesCurrent =
                    blocked.demandRevision == null || blocked.demandRevision.appliedRevision == currentRevision
                val approvalUnchanged = currentRevision == revision && refusalMatchesCurrent
                if (blocked.state != AttachmentTransferStateFfi.POLICY_BLOCKED || approvalUnchanged) {
                    throw classifyAutomaticPolicyBlock(request, senderAccountIdHex, type, blocked)
                }
            } catch (_: NativeAttachmentPausedException) {
                Log.i(INCOMING_ATTACHMENT_TAG, "attachment_work_paused type=${type?.preferenceKey ?: "unknown"}")
            }
        }
        throw AttachmentPermissionPendingException()
    }

    private suspend fun classifyAutomaticPolicyBlock(
        request: AttachmentTransferRequest,
        senderAccountIdHex: String?,
        type: MediaAutoDownloadType?,
        blocked: NativeAttachmentTerminalException,
    ): Throwable {
        if (blocked.state != AttachmentTransferStateFfi.POLICY_BLOCKED) return blocked
        val hold = host.automaticAttachmentSourceHold(request.accountRef, request.groupIdHex, senderAccountIdHex)
        return hold?.toDurableException(type) ?: blocked
    }

    /**
     * Holds automatic work to the live policy for [type] and source authorization (confirmed accepted group
     * and unblocked sender), then waits until the native runtime holds an approval that allows [type], and
     * returns that approval's host revision. Live inputs can change before their refresh runs, so an approval
     * that was merely applied could still be the previous network's denial. An approval that never lands asks
     * for a fresh one before the work retries. A network hold carries the narrowest network the policy could
     * allow [type] on, so the worker can wait for it in WorkManager.
     */
    private suspend fun awaitAutomaticAttachmentAdmission(
        request: AttachmentTransferRequest,
        senderAccountIdHex: String?,
        type: MediaAutoDownloadType?,
    ): Long {
        val policy = host.automaticAttachmentPolicy(request.accountRef)
        val policyHold = if (type == null) AutomaticAttachmentHold.Disabled else policy.hold(type)
        val deferred =
            when {
                policyHold != null || type == null ->
                    AttachmentAutomaticPolicyDeferredException(
                        type = type,
                        hold = policyHold ?: AutomaticAttachmentHold.Disabled,
                        networkType = type?.let(policy::networkType) ?: NetworkType.CONNECTED,
                    )
                else ->
                    host
                        .automaticAttachmentSourceHold(request.accountRef, request.groupIdHex, senderAccountIdHex)
                        ?.toDurableException(type = type)
            }
        if (deferred != null) throw deferred
        val allowedType = checkNotNull(type)
        return withTimeoutOrNull(NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS) {
            host.nativeAttachmentPermissions.awaitApplied(request.accountRef) { it.allows(allowedType) }
        } ?: run {
            // A refresh still applying under the latest revision is left to land: starting another would revoke and
            // supersede it, and every album worker that timed out together would keep superseding the others.
            host.refreshAfterSettleTimeout()
            throw AttachmentPermissionPendingException()
        }
    }
}

/** Wires [AppAttachmentDownloads] against this app state's caches, policy, and source-authorization guards. */
internal fun WhiteNoiseAppState.newAppAttachmentDownloads(): AppAttachmentDownloads =
    AppAttachmentDownloads(mutationsScope, WhiteNoiseAppAttachmentDownloadsHost(this))

/** Delegates [AppAttachmentDownloadsHost] operations to the process-wide [WhiteNoiseAppState]. */
private class WhiteNoiseAppAttachmentDownloadsHost(
    private val state: WhiteNoiseAppState,
) : AppAttachmentDownloadsHost {
    override val diskMediaCache get() = state.diskMediaCache

    override val nativeAttachmentPermissions get() = state.attachmentPermissionRefresh.permissions

    override fun cachedMediaPlaintext(cacheKey: String) = state.cachedMediaPlaintext(cacheKey)

    override fun cacheMediaPlaintext(
        cacheKey: String,
        plaintext: ByteArray,
        bodyToken: AttachmentBodyFence.Token?,
    ) = state.cacheMediaPlaintext(cacheKey, plaintext, bodyToken)

    override fun beginHostPerformance(operation: HostPerformanceOperationFfi) = state.beginHostPerformance(operation)

    override fun automaticAttachmentPolicy(accountRef: String) = state.automaticAttachmentPolicy(accountRef)

    override suspend fun automaticAttachmentSourceHold(
        accountRef: String,
        groupIdHex: String,
        senderAccountIdHex: String?,
    ) = state.automaticAttachmentSourceHold(
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        senderAccountIdHex = senderAccountIdHex,
        requireSender = true,
    )

    override fun refreshAfterSettleTimeout() = state.attachmentPermissionRefresh.refreshAfterSettleTimeout()
}
