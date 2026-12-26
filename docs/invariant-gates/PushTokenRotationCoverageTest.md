# PushTokenRotationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/PushTokenRotationCoverageTest.kt)

## Invariant

`MarmotFirebaseMessagingService.onNewToken` never lazily constructs a cold `WhiteNoiseAppState` and routes through `ToAppRuntime` only when an already-initialized runtime has `marmotRuntime != null` and `!startupAccountListPending`; otherwise it atomically commits the rotated token and pending sync marker via `PushTokenStore.recordRotatedTokenAndPendingSync`, triggers `NotificationStreamForegroundService.syncNativePushRegistration`, and confirms a durable `NativePushRegistrationSyncWorker` backup (delayed when FGS start succeeded or immediate on rejection), while warm rotations and deferred delivery-mode drains schedule durable recovery on failure and passive startup scans skip `RUNNING` or permission-denied work, but never give up on a pending token because of earlier failures (#5384, #6353).

## Owning primitive or boundary

`notifications/MarmotFirebaseMessagingService.kt`, `notifications/NativePushRegistrationSyncWorker.kt`, `notifications/PushTokenStoreRegistrationSync.kt`, `notifications/NotificationStreamForegroundService.kt`, `state/NotificationDeliveryController.kt`, `state/NotificationDeliveryControllerModeOwnership.kt`
