package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_TAG_BYTES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/** Owns navigation-scoped attachment-open intent, while transfers remain independently durable. */
@Suppress("TooManyFunctions") // Cohesive lifecycle boundary for one attachment-open intent.
internal class AttachmentOpenCoordinator(
    private val intentStore: AttachmentDownloadIntentStore,
    private val scope: CoroutineScope,
    private val enqueue: (AttachmentTransferRequest, AttachmentDownloadPriority) -> Unit,
    private val visibility: (AttachmentOpenDestination?, AttachmentOpenRequest) -> Boolean,
    // Every persisted intent mutation shares one injectable dispatcher so tests
    // can observe a revocation that normally settles after the click returns.
    private val persistence: CoroutineDispatcher = Dispatchers.IO,
) {
    @Volatile
    private var destination: AttachmentOpenDestination? = null

    private val dispatchLifetimes = ConcurrentHashMap<AttachmentOpenRequest, StalenessGuard>()
    private val revokedRequests = ConcurrentHashMap.newKeySet<AttachmentOpenRequest>()
    private val userActions = StalenessGuard()

    // staleness-exempt: observable open-intent version consumed by Compose.
    var revision by mutableIntStateOf(0)
        private set

    fun setDestination(next: AttachmentOpenDestination?) {
        if (destination == next) return
        userActions.advance()
        dispatchLifetimes.values.forEach { it.advance() }
        dispatchLifetimes.clear()
        revokedRequests.clear()
        destination = next
        revision += 1
        AttachmentOpenTrace.cancelOutside(next)
        scope.launch {
            withContext(persistence) {
                intentStore.retainOpenIntentsForCurrentDestination { destination }
            }
        }
    }

    /** Reserves the newest viewer gesture while native admission runs, without creating a persisted open intent. */
    fun beginUserAction(): Long = userActions.advance()

    /** A newer tap or navigation invalidates delayed admission callbacks from older gestures. */
    fun isCurrentUserAction(token: Long): Boolean = userActions.isCurrent(token)

    /** Binds a transfer request to the currently visible destination generation. */
    fun openRequest(request: AttachmentTransferRequest): AttachmentOpenRequest? =
        destination
            ?.takeIf { it.matches(request) }
            ?.let { AttachmentOpenRequest(request, it.navigationGeneration) }

    /** Persists a fresh viewer intent and supersedes any older cancellation cleanup. */
    fun requestOpen(request: AttachmentTransferRequest): Boolean {
        val openRequest = openRequest(request) ?: return false
        // A fresh tap supersedes a cancel whose durable revocation has not
        // reached disk yet, so that revocation must not remove this new intent.
        userActions.advance()
        dispatchLifetimes.getOrPut(openRequest, ::StalenessGuard).advance()
        revokedRequests.remove(openRequest)
        AttachmentOpenTrace.begin(openRequest)
        intentStore.markOpenIntent(openRequest)
        AttachmentOpenTrace.phase(openRequest, AttachmentOpenPhase.RequestPersisted)
        enqueue(request, AttachmentDownloadPriority.Interactive)
        AttachmentOpenTrace.phase(openRequest, AttachmentOpenPhase.InteractiveQueueAdmitted)
        revision += 1
        return true
    }

    /**
     * Persists a reader's in-place download and promotes its transfer. It is recorded apart from open intents and
     * traces no open, so nothing it fetches is ever launched.
     */
    fun requestDownload(request: AttachmentTransferRequest): Boolean {
        val openRequest = openRequest(request) ?: return false
        // A fresh tap supersedes a cancel whose durable revocation has not reached disk yet.
        userActions.advance()
        dispatchLifetimes.getOrPut(openRequest, ::StalenessGuard).advance()
        revokedRequests.remove(openRequest)
        intentStore.markDownloadIntent(openRequest)
        enqueue(request, AttachmentDownloadPriority.Interactive)
        revision += 1
        return true
    }

    /** Whether an in-place download is still armed; a cancelled one stops counting before its removal is durable. */
    fun hasDownloadIntent(request: AttachmentOpenRequest): Boolean {
        if (request in revokedRequests) return false
        return intentStore.hasDownloadIntent(request)
    }

    /** Retires a finished in-place download exactly once. */
    suspend fun consumeDownload(request: AttachmentOpenRequest): Boolean {
        val consumed = withContext(persistence) { intentStore.consumeDownloadIntent(request) }
        return consumed
    }

    /** A cancelled gesture becomes undispatchable before its durable removal reaches disk. */
    fun hasIntent(request: AttachmentOpenRequest): Boolean {
        if (request in revokedRequests) return false
        return intentStore.hasDispatchableOpenIntent(request)
    }

    /** Captures this file gesture so cancellation or a newer tap fences an already-claimed external launch. */
    fun captureDispatchGuard(request: AttachmentOpenRequest): () -> Boolean {
        val lifetime = dispatchLifetimes.getOrPut(request, ::StalenessGuard)
        val token = lifetime.capture()
        return {
            dispatchLifetimes[request] === lifetime &&
                request !in revokedRequests &&
                lifetime.isCurrent(token) &&
                isVisible(request)
        }
    }

    @Suppress("MaxLineLength") // Keep this single-argument expression in ktlint's required form.
    suspend fun claim(request: AttachmentOpenRequest): AttachmentOpenIntentClaim? = withContext(persistence) { intentStore.claimOpenIntent(request) }

    @Suppress("MaxLineLength") // Keep this single-argument expression in ktlint's required form.
    suspend fun consume(request: AttachmentOpenRequest): Boolean = withContext(persistence) { intentStore.consumeOpenIntent(request) }

    suspend fun beginInstallPermission(request: AttachmentOpenRequest): Boolean =
        withContext(persistence) { intentStore.beginInstallPermissionRequest(request) }

    suspend fun finishInstallPermission(request: AttachmentOpenRequest): Boolean =
        withContext(persistence) { intentStore.finishInstallPermissionRequest(request) }

    fun abandonInstallPermission(request: AttachmentOpenRequest) {
        intentStore.abandonInstallPermissionRequest(request)
        revision += 1
    }

    /**
     * Fences this file immediately, then durably drops its pending handoff. The revision bump
     * restarts the composition effect, which then finds no intent, so a
     * cancelled transfer cannot leave the card stuck in its opening state.
     * Clearing the persisted intent needs disk work, and it runs on this
     * coordinator's scope so a card that leaves the screen mid-cancel still
     * finishes the revocation.
     */
    fun cancelOpen(request: AttachmentOpenRequest) {
        AttachmentOpenTrace.finish(request, "cancelled_by_user")
        val lifetime = dispatchLifetimes.getOrPut(request, ::StalenessGuard)
        val openToken = lifetime.advance()
        revokedRequests.add(request)
        revision += 1
        scope.launch {
            withContext(persistence) {
                intentStore.consumeOpenIntentUnlessSuperseded(request) { !lifetime.isCurrent(openToken) }
            }
            revision += 1
        }
    }

    /** Failed dispatch cannot restore an intent that cancellation has already revoked. */
    fun restore(request: AttachmentOpenRequest) {
        if (request !in revokedRequests) intentStore.restoreOpenIntent(request)
    }

    fun isVisible(request: AttachmentOpenRequest): Boolean = visibility(destination, request)
}

internal enum class AttachmentOpenPhase(
    val wireName: String,
) {
    Tap("tap"),
    RequestPersisted("request_persisted"),
    InteractiveQueueAdmitted("interactive_queue_admitted"),
    MaterializationStarted("materialization_started"),
    WaitingForDurableAvailability("waiting_for_durable_availability"),
    DurableAvailabilityObserved("durable_availability_observed"),
    CacheArtifactReady("cache_artifact_ready"),
    LifecycleEligibility("lifecycle_eligibility"),
    VisibilityEligibility("visibility_eligibility"),
    PlatformDispatchStarted("platform_dispatch_started"),
    PlatformDispatchResult("platform_dispatch_result"),
    NavigationCancelled("navigation_cancelled"),
    TerminalResult("terminal_result"),
}

/**
 * Bounded, process-local phase timing for attachment opens. Emitted lines carry
 * only an ephemeral sequence, phase, duration, and finite outcome — never
 * account/group/message identifiers or filenames.
 */
internal class AttachmentOpenTraceRegistry(
    private val nowMs: () -> Long,
    private val emit: (String) -> Unit,
) {
    private data class Entry(
        val sequence: Long,
        val startedAtMs: Long,
    )

    private val entries = linkedMapOf<AttachmentOpenRequest, Entry>()
    private var nextSequence = 0L

    fun begin(request: AttachmentOpenRequest) {
        synchronized(entries) {
            val now = nowMs()
            val entry = Entry(sequence = ++nextSequence, startedAtMs = now)
            entries[request] = entry
            trimToBound()
            emitLine(entry, AttachmentOpenPhase.Tap, now, outcome = null, recovered = false)
        }
    }

    fun phase(
        request: AttachmentOpenRequest,
        phase: AttachmentOpenPhase,
        outcome: String? = null,
    ) {
        synchronized(entries) {
            val now = nowMs()
            val existing = entries[request]
            val entry = existing ?: Entry(sequence = ++nextSequence, startedAtMs = now)
            if (existing == null) {
                entries[request] = entry
                trimToBound()
            }
            emitLine(entry, phase, now, outcome, recovered = existing == null)
        }
    }

    fun finish(
        request: AttachmentOpenRequest,
        outcome: String,
    ) {
        phase(request, AttachmentOpenPhase.TerminalResult, outcome)
        synchronized(entries) { entries.remove(request) }
    }

    fun cancelOutside(destination: AttachmentOpenDestination?) {
        synchronized(entries) {
            val cancelled =
                entries.keys.filter { request -> destination == null || request.destination != destination }
            cancelled.forEach { request ->
                val entry = entries.remove(request) ?: return@forEach
                emitLine(
                    entry,
                    AttachmentOpenPhase.NavigationCancelled,
                    nowMs(),
                    outcome = "destination_changed",
                    recovered = false,
                )
            }
        }
    }

    private fun emitLine(
        entry: Entry,
        phase: AttachmentOpenPhase,
        now: Long,
        outcome: String?,
        recovered: Boolean,
    ) {
        val fields =
            buildList {
                add("attachment_open")
                add("sequence=${entry.sequence}")
                add("phase=${phase.wireName}")
                add("elapsed_ms=${(now - entry.startedAtMs).coerceAtLeast(0L)}")
                if (recovered) add("recovered=true")
                outcome?.let { add("outcome=$it") }
            }
        emit(fields.joinToString(" "))
    }

    private fun trimToBound() {
        while (entries.size > MAX_ACTIVE_TRACES) {
            entries.remove(entries.keys.first())
        }
    }

    private companion object {
        const val MAX_ACTIVE_TRACES = 32
    }
}

internal object AttachmentOpenTrace {
    private const val TAG = "AttachmentOpenTrace"
    private val registry =
        AttachmentOpenTraceRegistry(
            nowMs = SystemClock::elapsedRealtime,
            emit = { line -> if (BuildConfig.DEBUG) Log.d(TAG, line) },
        )

    fun begin(request: AttachmentOpenRequest) = registry.begin(request)

    fun phase(
        request: AttachmentOpenRequest,
        phase: AttachmentOpenPhase,
        outcome: String? = null,
    ) = registry.phase(request, phase, outcome)

    fun finish(
        request: AttachmentOpenRequest,
        outcome: String,
    ) = registry.finish(request, outcome)

    fun cancelOutside(destination: AttachmentOpenDestination?) = registry.cancelOutside(destination)
}

internal data class SignOutOutcome(
    val nextActiveRef: String?,
    val phase: AppPhase,
)

/** Rethrows cancellation after Android cleanup, preserving the native cancellation as the primary cause. */
internal suspend fun rethrowSignOutCancellation(
    native: CancellationException?,
    boundary: CancellationException?,
) {
    val cancellation = native ?: boundary
    if (cancellation != null) throw cancellation
    currentCoroutineContext().ensureActive()
}

/**
 * The active-account ref and app phase after signing [activeRef] out. Sign-out
 * is a non-destructive session switch, so if another signed-in signing account
 * remains we switch to it and stay [AppPhase.Ready]; otherwise, drop to
 * [AppPhase.Onboarding] rather than leaving a MainShell rendered with no active
 * account or reactivating a retained signed-out identity.
 */
internal fun signOutOutcome(
    accounts: List<AccountSummaryFfi>,
    activeRef: String?,
): SignOutOutcome {
    val next = accounts.firstOrNull { it.label != activeRef && it.isSignedInSigningAccount() }?.label
    return SignOutOutcome(next, if (next == null) AppPhase.Onboarding else AppPhase.Ready)
}

/**
 * The profile in view after [wipedRef] was wiped. Removing a profile that was not in view leaves the one that was
 * ([inView]) where it is, as long as it is still signed in. Wiping the profile in view follows [signOutOutcome].
 */
internal fun nextActiveAfterWipe(
    accounts: List<AccountSummaryFfi>,
    wipedRef: String,
    inView: String?,
): String? =
    accounts.firstOrNull { it.label == inView && it.label != wipedRef && it.isSignedInSigningAccount() }?.label
        ?: signOutOutcome(accounts, wipedRef).nextActiveRef

/**
 * Persisted account entries that can sign through either local key material or
 * an external signer such as Amber. This is identity/signing-method inventory,
 * not a liveness or signer-reachability check: a non-running external signer is
 * still a signed-in signing account for account switchers, background sweeps,
 * and notification/account-count projections.
 */
internal fun AccountSummaryFfi.isSignedInSigningAccount(): Boolean =
    !signedOut &&
        label.isNotBlank() &&
        (localSigning || externalSigning)

/** Returns the stable identities of every locally signed-in signing account. */
internal fun List<AccountSummaryFfi>.signedInSigningAccountIds(): Set<String> =
    mapNotNullTo(mutableSetOf()) { account ->
        account.accountIdHex.takeIf { account.isSignedInSigningAccount() }
    }

/** Mirror a completed engine sign-out when its follow-up account refresh fails. */
internal fun reconcileCachedAccountsAfterSignOut(
    accounts: List<AccountSummaryFfi>,
    signedOutRef: String,
): List<AccountSummaryFfi> =
    accounts.map { account ->
        if (account.label == signedOutRef) {
            account.copy(signedOut = true, running = false)
        } else {
            account
        }
    }

/** p50, p95, and maximum monotonic elapsed time for one recovery phase. */
internal data class OfflineRecoveryPhaseLatency(
    val p50Millis: Long,
    val p95Millis: Long,
    val maximumMillis: Long,
)

/** Numeric-only aggregate emitted by the controlled 20-cycle device scenario. */
internal data class OfflineRecoveryLatencyReport(
    val completedCycles: Int,
    val phaseLatencies: Map<PerformancePhase, OfflineRecoveryPhaseLatency>,
)

/**
 * Aggregates one successful marker per generation and phase. Retry/pending
 * observations cannot make a failed attempt look like a completed cycle.
 */
internal fun offlineRecoveryLatencyReport(rows: List<NotificationNetworkRecoverySample>): OfflineRecoveryLatencyReport {
    val successful = rows.filter { it.result == PerformanceResult.SUCCESS }
    val completedGenerations =
        successful
            .asSequence()
            .filter { it.phase == PerformancePhase.RECOVERY_FIRST_VISIBLE_FRAME }
            .map { it.generation }
            .toSet()
    val phaseLatencies =
        successful
            .filter { it.generation in completedGenerations }
            .groupBy(NotificationNetworkRecoverySample::phase)
            .mapValues { (_, phaseSamples) ->
                phaseLatency(phaseSamples.map(NotificationNetworkRecoverySample::elapsedMillis))
            }
    return OfflineRecoveryLatencyReport(completedGenerations.size, phaseLatencies)
}

/** Calculates nearest-rank percentiles for a non-empty latency sample, such as one phase or the controlled message. */
internal fun phaseLatency(samples: List<Long>): OfflineRecoveryPhaseLatency {
    require(samples.isNotEmpty())
    val ordered = samples.sorted()
    return OfflineRecoveryPhaseLatency(
        p50Millis = nearestRank(ordered, P50_PERCENTILE),
        p95Millis = nearestRank(ordered, P95_PERCENTILE),
        maximumMillis = ordered.last(),
    )
}

private const val P50_PERCENTILE = 0.50
private const val P95_PERCENTILE = 0.95

/** Returns the conventional nearest-rank percentile from sorted values. */
private fun nearestRank(
    ordered: List<Long>,
    percentile: Double,
): Long {
    val index = (ceil(percentile * ordered.size).toInt() - 1).coerceIn(0, ordered.lastIndex)
    return ordered[index]
}

/** The stage of a single-file native upload, as MDK's transfer counter reports it. */
internal enum class FileUploadPhase {
    /** MDK is copying the staged file into the account's encrypted media store. */
    PREPARING,

    /** MDK is encrypting its staged copy once to fix the ciphertext's digest before sending it. */
    ENCRYPTING,

    /** The ciphertext is being sent to the media server. */
    UPLOADING,

    /** Every byte is sent, and the message itself is being admitted and published. */
    SENDING,
}

/**
 * Progress of one file-backed send. [phaseBytes] counts what the current phase has handled out of
 * [totalBytes], the file's own size, and [fraction] is the whole send's share of work done, so a ring
 * driven by it never moves backwards when the phase changes.
 */
internal data class FileUploadProgress(
    val phase: FileUploadPhase,
    val phaseBytes: Long,
    val totalBytes: Long,
    val fraction: Float,
)

/**
 * Reads MDK's transfer counter for a send of exactly one file of [plaintextBytes] bytes. MDK advances
 * one counter, keeping its maximum, across three passes: the copy into its media store (0 to N), the digest
 * pass that encrypts that copy (N to 2N), then the upload of the N + 16 byte ciphertext streamed from the copy
 * again (twice the ciphertext length plus the bytes sent). Once
 * every ciphertext byte is sent, the rest of the native call admits and publishes the message.
 *
 * Each item writes its own pass values into that one maximum, so the counter only describes a send of a
 * single file — an album's items would hide behind its largest one. The maximum also hides a fallback to
 * another media server after one accepted the whole body and then refused it, so that send reads as
 * Sending while the next server receives the file again. Returns null when there is nothing to show.
 */
internal fun fileUploadProgress(
    processed: Long,
    plaintextBytes: Long,
): FileUploadProgress? {
    if (plaintextBytes <= 0L || processed < 0L) return null
    val ciphertextBytes = plaintextBytes + FILE_BACKED_TAG_BYTES
    val uploadStart = 2 * ciphertextBytes
    val uploadEnd = uploadStart + ciphertextBytes
    val fraction = (processed.toDouble() / uploadEnd.toDouble()).coerceIn(0.0, 1.0).toFloat()
    return when {
        // A finished pass already belongs to the next step: after encryption MDK connects and signs before
        // the first byte leaves, which is Uploading with nothing sent rather than Encrypting at full.
        processed < plaintextBytes ->
            FileUploadProgress(FileUploadPhase.PREPARING, processed, plaintextBytes, fraction)
        processed < 2 * plaintextBytes ->
            FileUploadProgress(FileUploadPhase.ENCRYPTING, processed - plaintextBytes, plaintextBytes, fraction)
        processed < uploadEnd -> {
            // The file's own size is what a person recognises, so the trailing tag is not shown as bytes.
            val sent = (processed - uploadStart).coerceIn(0L, plaintextBytes)
            FileUploadProgress(FileUploadPhase.UPLOADING, sent, plaintextBytes, fraction)
        }
        else -> FileUploadProgress(FileUploadPhase.SENDING, plaintextBytes, plaintextBytes, 1f)
    }
}
