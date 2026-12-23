# ReconnectLatencyDiagnosticCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ReconnectLatencyDiagnosticCoverageTest.kt)

## Invariant

Best-effort `catchUpAccounts()` returns emit only `ACCOUNT_CATCH_UP_RETURNED` and never fabricate unobserved native subscription activation, replay completion, or durable ingest milestones; production recovery and banner diagnostic samples carry no message text or account, group, or relay identifiers; and banner transitions are recorded separately from catch-up and message visibility phases.

## Owning primitive or boundary

`state/NotificationNetworkRecovery.kt`, `state/PushWakeRecoveryController.kt`, `state/ReconnectLatencyMeasurement.kt`, `ui/chats/ConnectivityBannerState.kt`, `diagnostics/PerformancePhase.kt`
