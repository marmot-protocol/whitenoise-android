package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5281: best-effort catch-up returns never fabricate unobserved native milestones,
 * production reconnect diagnostics carry no message text or identifiers, and banner transitions are
 * recorded separately from message recovery phases.
 */
class ReconnectLatencyDiagnosticCoverageTest {
    @Test
    fun bestEffortCatchUpReturnsEmitOnlyAccountCatchUpReturnedWithoutFabricatedNativePhases() {
        val recoverySource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/NotificationNetworkRecovery.kt")
        val pushWakeSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt")
        val phaseSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/diagnostics/PerformancePhase.kt")

        val catchUpReturnedBody = recoverySource.functionBody("catchUpReturned")
        val instrumentedCatchUpBody = pushWakeSource.functionBody("instrumentedCatchUpAccounts")

        assertTrue(
            "best-effort catch-up return must emit ACCOUNT_CATCH_UP_RETURNED",
            "PerformancePhase.ACCOUNT_CATCH_UP_RETURNED" in catchUpReturnedBody &&
                "PerformancePhase.ACCOUNT_CATCH_UP_RETURNED" in instrumentedCatchUpBody,
        )
        listOf(
            "ACCOUNT_SUBSCRIPTION_ACTIVATED",
            "CURRENT_REPLAY_COMPLETE",
            "DURABLE_INGEST_READY",
            "ACCOUNT_CATCH_UP_READY",
        ).forEach { forbidden ->
            assertFalse(
                "NotificationNetworkRecovery.catchUpReturned must not fabricate $forbidden",
                forbidden in catchUpReturnedBody,
            )
            assertFalse(
                "PushWakeRecoveryController.instrumentedCatchUpAccounts must not fabricate $forbidden",
                forbidden in instrumentedCatchUpBody,
            )
        }
        assertFalse(
            "PerformancePhase must retire the misleading ACCOUNT_CATCH_UP_READY best-effort label",
            "ACCOUNT_CATCH_UP_READY" in phaseSource,
        )
    }

    @Test
    fun productionRecoveryDiagnosticsStayIdentifierFreeAndRecordBannerTimingSeparately() {
        val bannerSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ConnectivityBannerState.kt")
        val bannerEffect = bannerSource.functionBody("rememberChatListConnectivityState")

        assertTrue(
            "ConnectivityBannerState must record banner transitions separately via recoveryDiagnostics",
            "appState.recoveryDiagnostics.recordBannerState(" in bannerEffect,
        )
        val recoveryFields = NotificationNetworkRecoverySample::class.java.declaredFields
        assertTrue(
            "NotificationNetworkRecoverySample must not carry String fields (message text or identifiers)",
            recoveryFields.none { it.type == String::class.java },
        )
        val bannerFields = ConnectivityBannerTimingSample::class.java.declaredFields
        assertTrue(
            "ConnectivityBannerTimingSample must not carry String fields (message text or identifiers)",
            bannerFields.none { it.type == String::class.java },
        )
    }

    @Test
    fun bestEffortReturnWithNoIndependentNativeMilestoneLeavesNativePhasesUnknownAtRuntime() {
        var now = 5_000L
        val diagnostics =
            testRecoveryDiagnostics(
                nowMillis = { now },
                traceFactory = { testRecoveryTrace(1L, now) },
            )
        diagnostics.networkRestored(1L)
        diagnostics.attemptStarted(1L, 1)
        now += 120L
        diagnostics.catchUpReturned(1L, 1)
        now += 80L
        diagnostics.firstVisibleFrame(1L)

        val phases = diagnostics.samples().map(NotificationNetworkRecoverySample::phase)
        assertTrue(PerformancePhase.ACCOUNT_CATCH_UP_RETURNED in phases)
        assertFalse(PerformancePhase.ACCOUNT_SUBSCRIPTION_ACTIVATED in phases)
        assertFalse(PerformancePhase.CURRENT_REPLAY_COMPLETE in phases)
        assertFalse(PerformancePhase.DURABLE_INGEST_READY in phases)

        val interval =
            observedPhaseIntervalMillis(
                samples = diagnostics.samples(),
                generation = 1L,
                startPhase = PerformancePhase.CURRENT_REPLAY_COMPLETE,
                endPhase = PerformancePhase.RECOVERY_FIRST_VISIBLE_FRAME,
            )
        assertTrue("Unobserved replay phase must stay Unknown, got $interval", interval is PhaseIntervalOutcome.Unknown)
    }
}
