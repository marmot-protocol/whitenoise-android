package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import kotlinx.coroutines.CoroutineScope

/** Builds a numeric-only diagnostics collector without enabling logcat output. */
internal fun testRecoveryDiagnostics(
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
    traceFactory: () -> PerformanceTrace? = { null },
    traceRecorder: (
        PerformanceTrace?,
        PerformancePhase,
        Long,
        PerformanceResult,
        PerformanceLayer,
        Int?,
        Int?,
    ) -> Unit = { _, _, _, _, _, _, _ -> },
): NotificationNetworkRecoveryDiagnostics =
    NotificationNetworkRecoveryDiagnostics(
        nowMillis = nowMillis,
        traceFactory = traceFactory,
        traceRecorder = traceRecorder,
    )

/** Optional coordinator callbacks for network recovery unit tests. */
internal data class RecoveryCoordinatorHooks(
    val wakeDurableOutbound: suspend () -> Boolean = { true },
    val awaitRetry: suspend (Long, Int) -> Unit = { _, _ -> },
    val onDrainCompleted: () -> Unit = {},
    val onRecoveryAttemptStarted: suspend (Long) -> Unit = {},
    val onRecoveryExhausted: (Long, NotificationNetworkRecoveryOutcome) -> Unit = { _, _ -> },
)

/** Builds a coordinator with deterministic no-op diagnostics and default online/receiver readiness. */
internal fun CoroutineScope.testRecoveryCoordinator(
    catchUpAccounts: suspend () -> AccountCatchUpResult,
    hooks: RecoveryCoordinatorHooks = RecoveryCoordinatorHooks(),
): NotificationNetworkRecoveryCoordinator =
    NotificationNetworkRecoveryCoordinator(
        scope = this,
        shouldContinue = { true },
        wakeDurableOutbound = hooks.wakeDurableOutbound,
        ensureNotificationReceiverActive = { true },
        catchUpAccounts = catchUpAccounts,
        awaitRetry = hooks.awaitRetry,
        onDrainCompleted = hooks.onDrainCompleted,
        onRecoveryAttemptStarted = hooks.onRecoveryAttemptStarted,
        onRecoveryExhausted = hooks.onRecoveryExhausted,
        diagnostics = testRecoveryDiagnostics(nowMillis = { 0L }),
    )

/** Builds a synthetic sync-catch-up performance trace for recovery diagnostics tests. */
internal fun testRecoveryTrace(
    generation: Long,
    startedAtMillis: Long = 0L,
): PerformanceTrace =
    PerformanceTrace(
        operation = PerformanceOperation.SYNC_CATCH_UP,
        sessionGeneration = 1L,
        operationId = generation,
        startedAtMs = startedAtMillis,
    )
