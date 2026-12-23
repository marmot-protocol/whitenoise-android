# MarmotMaintenanceLifecycleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MarmotMaintenanceLifecycleCoverageTest.kt)

## Invariant

`WhiteNoiseAppState` pauses MDK per-account maintenance when backgrounded or task-removed, resumes on foreground and during push/notification/reconnect wake leases, preserves state across account changes and runtime replacement, and dispatches every native `pauseMaintenance`/`resumeMaintenance` call off-main on `marmotTransferDispatcher` (isolated from `marmotIoDispatcher`) with cancellation propagation (#3580, #5641). Process-owned link and history import reads hold a bounded wake for their account (#5586), and scheduled backup passes wait for that account's maintenance resume before calling MDK (#3655).

## Owning primitive or boundary

`state/MarmotMaintenanceLifecycle.kt`, `state/AppStateMaintenanceLifecycle.kt`, `state/AppState.kt`, `state/AppStateBootstrapStartup.kt`, `state/AppStatePushWakeRecovery.kt`, `state/AccountInventory.kt`, `state/DeviceLinkAttemptHistory.kt`, `state/NotificationEventNotices.kt`, `state/AppStateHistoryBackups.kt`
