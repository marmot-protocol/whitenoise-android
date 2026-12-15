package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import dev.ipf.whitenoise.android.diagnostics.StartupPerformanceDiagnostics
import java.util.Locale

private data class PendingAccountSwitchTrace(
    val accountRef: String,
    val startedAtMs: Long,
    val performance: PerformanceTrace? = null,
)

/** Callbacks [AppPerformanceTrace] needs from the process-wide app state. */
internal interface AppPerformanceTraceHost {
    val activeAccountRef: String?
    val accounts: List<AccountSummaryFfi>

    /** Runs after the first local frame is recorded, to release the deferred startup unread reconciliation. */
    fun onStartupFirstLocalFrameRecorded()
}

/**
 * Owns the account-switch latency trace and the once-only startup readiness marks
 * that [WhiteNoiseAppState] used to record inline.
 */
@Suppress("TooManyFunctions") // One cohesive trace owner; each function is a small guarded mark.
internal class AppPerformanceTrace(
    private val startupPerformance: StartupPerformanceDiagnostics,
    private val host: AppPerformanceTraceHost,
) {
    private var pendingAccountSwitchTrace: PendingAccountSwitchTrace? = null
    private var startupSystemSplashHandoffRecorded = false
    private var startupLocalRowsRecorded = false
    private var startupMemberDerivedLocalRecorded = false
    private var startupFirstLocalFrameRecorded = false

    internal var startupRelayCatchUpRecorded = false
        private set

    internal fun recordAccountSwitchPreloadStage(
        accountRef: String,
        stage: String,
        rowCount: Int,
    ) {
        val trace = pendingAccountSwitchTrace ?: return
        if (trace.accountRef != accountRef) return
        val elapsedMs = (SystemClock.elapsedRealtime() - trace.startedAtMs).coerceAtLeast(0L)
        recordAccountSwitchPerformance(trace.performance, stage, elapsedMs, rowCount)
        appStateDebug { "account-switch $stage +${elapsedMs}ms rows=$rowCount" }
    }

    internal fun recordAccountSwitchIdentityState(
        accountRef: String,
        snapshot: AccountSwitchLocalSnapshot,
    ) {
        val trace = pendingAccountSwitchTrace ?: return
        if (trace.accountRef != accountRef) return
        val elapsedMs = (SystemClock.elapsedRealtime() - trace.startedAtMs).coerceAtLeast(0L)
        val counts =
            accountSwitchIdentityStateCounts(
                snapshot = snapshot,
                topBarProfileIds = accountSwitchProfileSeedIds(emptyList(), host.accounts, accountRef),
            )
        appStateDebug { "account-switch identity-state +${elapsedMs}ms ${counts.privacySafeTrace()}" }
    }

    /**
     * Starts or clears the latency trace when a switch is requested, before setup routing and restoration, so its
     * elapsed time covers the whole path from the tap. Debug builds always trace, and any build traces while a
     * WNPerf diagnostic session is active, so release switches can be measured.
     */
    internal fun updatePendingAccountSwitchTrace(
        label: String,
        switchingAccounts: Boolean,
    ) {
        // A first activation has no previous account, so it is not a switch and is not traced.
        val tracked = switchingAccounts && host.activeAccountRef != null
        val performance =
            if (tracked) {
                InteractionPerformance.begin(PerformanceInteraction.ACCOUNT_SWITCH)
                PerformanceDiagnostics.begin(PerformanceOperation.ACCOUNT_SWITCH)
            } else {
                null
            }
        if (tracked && (BuildConfig.DEBUG || performance != null)) {
            pendingAccountSwitchTrace =
                PendingAccountSwitchTrace(
                    accountRef = label,
                    startedAtMs = SystemClock.elapsedRealtime(),
                    performance = performance,
                )
        } else {
            // Any newer request supersedes a pending trace, so its stages cannot land on an older operation.
            pendingAccountSwitchTrace = null
        }
    }

    /**
     * Records the local SQLite chat-row boundary independently from roster and
     * profile projection. Logs timing and a small count only—never account ids.
     */
    internal fun recordAccountSwitchLocalRowsReady(
        accountRef: String,
        rowCount: Int,
    ) {
        if (host.activeAccountRef != accountRef) return
        if (!startupLocalRowsRecorded) {
            startupLocalRowsRecorded = true
            startupPerformance.record(PerformancePhase.CACHED_CHAT_ROWS_READY)
        }
        recordPendingAccountSwitchStage(accountRef, "cached-chat-rows-ready", rowCount)
    }

    /** Records how many stored chat images are available and decoded at activation. */
    internal fun recordStartupAvatarPreparation(
        renderableAssets: Int,
        decodedAssets: Int,
    ) {
        startupPerformance.record(PerformancePhase.STARTUP_AVATARS_RENDERABLE, count = renderableAssets)
        startupPerformance.record(PerformancePhase.STARTUP_AVATARS_DECODED, count = decodedAssets)
    }

    /** Records the point where every cached row has a local member projection. */
    internal fun recordAccountSwitchMemberDerivedLocalReady(
        accountRef: String,
        rowCount: Int,
    ) {
        if (host.activeAccountRef != accountRef) return
        if (!startupMemberDerivedLocalRecorded) {
            startupMemberDerivedLocalRecorded = true
            startupPerformance.record(PerformancePhase.MEMBER_DERIVED_LOCAL_READY)
        }
        recordPendingAccountSwitchStage(accountRef, "member-derived-local-ready", rowCount)
    }

    /**
     * Logs an elapsed-time mark for the account switch in flight. Debug builds only. A mark naming [accountRef]
     * is dropped unless that account is the switch's target, so the outgoing account's rebind cannot pose as it.
     */
    internal fun recordAccountSwitchMark(
        stage: String,
        accountRef: String? = null,
    ) {
        val trace = pendingAccountSwitchTrace ?: return
        if (accountRef != null && trace.accountRef != accountRef) return
        val elapsedMs = (SystemClock.elapsedRealtime() - trace.startedAtMs).coerceAtLeast(0L)
        recordAccountSwitchPerformance(trace.performance, stage, elapsedMs)
        appStateDebug { "account-switch $stage +${elapsedMs}ms" }
    }

    private fun recordPendingAccountSwitchStage(
        accountRef: String,
        stage: String,
        rowCount: Int,
    ) {
        val trace = pendingAccountSwitchTrace ?: return
        if (trace.accountRef != accountRef) return
        val elapsedMs = (SystemClock.elapsedRealtime() - trace.startedAtMs).coerceAtLeast(0L)
        recordAccountSwitchPerformance(trace.performance, stage, elapsedMs, rowCount)
        appStateDebug { "account-switch $stage +${elapsedMs}ms rows=$rowCount" }
    }

    /**
     * Records switch-to-first-local-frame latency without logging an account id.
     * A stale controller cannot finish a newer switch's trace.
     */
    @Suppress("ReturnCount") // Stale controllers and absent/superseded traces are independent terminal states.
    internal fun recordAccountSwitchLocalSnapshotRendered(
        accountRef: String,
        rowCount: Int,
    ) {
        // A controller that was superseded during startup can still finish its
        // already-awaited draw. It must not publish the process-wide local-ready
        // boundary or start the deferred unread fold for the new account.
        if (host.activeAccountRef != accountRef) return
        recordStartupLocalSnapshotRendered()
        val trace = pendingAccountSwitchTrace ?: return
        if (trace.accountRef != accountRef) return
        pendingAccountSwitchTrace = null
        // The chat list drew two Choreographer callbacks ago, so its frame precedes the current one.
        InteractionPerformance.usefulFrame(PerformanceInteraction.ACCOUNT_SWITCH, previousFrame = true)
        val elapsedMs = (SystemClock.elapsedRealtime() - trace.startedAtMs).coerceAtLeast(0L)
        recordAccountSwitchPerformance(trace.performance, "first-local-frame", elapsedMs, rowCount)
        appStateDebug { "account-switch first-local-frame +${elapsedMs}ms rows=$rowCount" }
    }

    /** Called only after the controller's authoritative SQLite snapshot drew. */
    private fun recordStartupLocalSnapshotRendered() {
        if (!startupFirstLocalFrameRecorded) {
            startupFirstLocalFrameRecorded = true
            startupPerformance.record(PerformancePhase.FIRST_LOCAL_FRAME)
        }
        host.onStartupFirstLocalFrameRecorded()
    }

    /** Records the first frame where app-owned Compose UI replaces the system splash. */
    internal fun recordStartupSystemSplashHandoff() {
        if (startupSystemSplashHandoffRecorded) return
        startupSystemSplashHandoffRecorded = true
        startupPerformance.record(PerformancePhase.SYSTEM_SPLASH_HANDOFF)
    }

    internal fun recordStartupRelayCatchUpReady() {
        if (startupRelayCatchUpRecorded) return
        startupRelayCatchUpRecorded = true
        startupPerformance.record(PerformancePhase.RELAY_CATCH_UP_READY)
    }
}

/**
 * Whether MDK holds [request]'s body parked for lack of storage, read once and without demanding anything. A park only
 * follows a demand, so a surface entered after one can restore the reader's earlier download instead of offering
 * Download again. Only a request whose native target is already known is read, so no history paging runs.
 */
internal suspend fun WhiteNoiseAppState.nativeAttachmentParkedForStorage(request: AttachmentTransferRequest): Boolean =
    nativeAttachmentState(request) == AttachmentTransferStateFfi.STORAGE_BLOCKED

/** [request]'s native transfer state, read once without requesting or watching it; null when it cannot be read. */
internal suspend fun WhiteNoiseAppState.nativeAttachmentState(request: AttachmentTransferRequest) =
    request.nativeTarget()?.let { target ->
        runCatchingCancellable {
            marmotIo {
                attachmentTransferSnapshot(request.accountRef, request.groupIdHex, listOf(target.toFfi()))
                    .items
                    .singleOrNull()
                    ?.state
            }
        }.getOrNull()
    }

/** The reader-facing identity of an attachment, the same however its native source is resolved. */
private fun AttachmentTransferRequest.parkKey(): String = "$accountRef|$groupIdHex|$messageIdHex|$attachmentIndex"

/**
 * Records that the reader's own download of [request] is parked for storage. Kept for this process only, bounded, and
 * dropped at an account boundary.
 */
internal fun WhiteNoiseAppState.recordReaderParkedDownload(request: AttachmentTransferRequest) {
    readerParkedDownloads.add(request.parkKey())
}

/**
 * Whether the reader's own earlier download of [request] is still parked for storage: it was recorded in this process,
 * and MDK still holds the body parked. MDK does not say which demand parked a body, and an automatic download is never
 * recorded, so reopening its chat never turns it into an explicit request against the reader's settings. A record
 * whose park has ended is dropped.
 */
internal suspend fun WhiteNoiseAppState.readerDownloadParkedForStorage(request: AttachmentTransferRequest): Boolean {
    val key = request.parkKey()
    if (key !in readerParkedDownloads) return false
    val parked = nativeAttachmentParkedForStorage(request)
    if (!parked) readerParkedDownloads.remove(key)
    return parked
}

/** Inline account profiles that the chat-list top bar can render at once. */
internal const val MAX_TOP_BAR_OTHER_ACCOUNTS = 3

/**
 * Signed-in signing accounts other than [activeLabel], for the chat-list top
 * bar's one-tap switcher row. Signed-out, read-only (neither local nor
 * external signer), and blank-label entries are excluded (they are not one-tap
 * switch targets from the chat-list chrome).
 *
 * Returns empty when [activeLabel] is null. A destructive Sign Out & Wipe
 * transiently nulls the active account while it drains the wiped account's
 * streams (#610), *before* [WhiteNoiseAppState.accounts] is refreshed. Without
 * this guard the "other accounts" filter (`label != activeLabel`) would match
 * every entry in the still-stale list and flash the just-wiped account — and
 * any account lingering in that pre-refresh snapshot — until the wipe settles
 * (#809). The row's premise is "accounts other than the active one," which is
 * undefined with no active account, so it must present nothing across that
 * transition.
 */
internal fun otherAccountAvatars(
    accounts: List<AccountSummaryFfi>,
    activeLabel: String?,
): List<AccountSummaryFfi> {
    if (activeLabel == null) return emptyList()
    return accounts.filter { account ->
        account.isSignedInSigningAccount() &&
            account.label != activeLabel
    }
}

/**
 * Profiles that must be materialized before an account-switch composition is
 * published. Direct-chat peers seed the target chat list, while the bounded
 * account ids seed the other-account avatars rendered in its top bar.
 */
internal fun accountSwitchProfileSeedIds(
    directPeerIds: List<String>,
    accounts: List<AccountSummaryFfi>,
    targetAccountRef: String,
): List<String> =
    (
        directPeerIds +
            otherAccountAvatars(accounts, targetAccountRef)
                .take(MAX_TOP_BAR_OTHER_ACCOUNTS)
                .map(AccountSummaryFfi::accountIdHex)
    ).distinctBy { it.lowercase(Locale.ROOT) }
