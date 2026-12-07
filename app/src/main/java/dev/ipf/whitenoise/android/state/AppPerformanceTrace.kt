package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import dev.ipf.whitenoise.android.diagnostics.StartupPerformanceDiagnostics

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
